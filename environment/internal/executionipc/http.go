package executionipc

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	callPath         = "/v1/call"
	execPath         = "/v1/exec"
	maxRequest       = 1 << 20
	maxResponse      = 4 << 20
	maxLSPDiagnostic = 4096

	// AuthorityGracePeriod is shared by local MCP execution and control authority tracking.
	AuthorityGracePeriod = 15 * time.Second
)

var (
	ErrExecutionRequired    = errors.New("run this command inside an Agent execution with a valid execution handle")
	ErrForbidden            = errors.New("this operation is not permitted in the current Agent execution")
	ErrUnavailable          = errors.New("this operation is not available yet")
	ErrInvalidArguments     = errors.New("invalid execution command arguments")
	ErrAuthorityUnavailable = errors.New("MCP authorization unavailable: Daemon has not reached READY or the Studio reconnect grace has expired")
)

// LSPQueryError is a user-visible diagnostic already sanitized by the LSP facade.
type LSPQueryError string

func (e LSPQueryError) Error() string { return string(e) }

type Request struct {
	Operation Operation `json:"operation"`
	Args      []string  `json:"args"`
	// Files contains explicit local file references keyed by argument name. The daemon
	// opens these paths only after resolving the registered tool schema; paths are never
	// included in an execution-control message.
	Files map[string]string `json:"files,omitempty"`
}

// Handler receives only the authorized identity and operation, never the bearer.
// Its context is canceled on disconnect or revocation. ErrUnavailable indicates an unwired operation.
type Handler func(context.Context, Identity, Request) (json.RawMessage, error)

// ExecRequest describes a command to execute in an authorized environment.
type ExecRequest struct {
	Target  string   `json:"target"`
	Workdir string   `json:"workdir"`
	Argv    []string `json:"argv"`
}

type ExecStatus string

const (
	ExecNotStarted ExecStatus = "NOT_STARTED"
	ExecExited     ExecStatus = "EXITED"
	ExecTerminated ExecStatus = "TERMINATED"
	ExecUnknown    ExecStatus = "UNKNOWN"
)

// ExecResult reports the known outcome separately from the optional process exit code.
type ExecResult struct {
	OperationID string     `json:"operationId"`
	Status      ExecStatus `json:"status"`
	ExitCode    *uint32    `json:"exitCode,omitempty"`
}

func (r ExecResult) valid() bool {
	if r.OperationID == "" {
		return false
	}
	switch r.Status {
	case ExecExited, ExecTerminated:
		return true
	case ExecNotStarted, ExecUnknown:
		return r.ExitCode == nil
	default:
		return false
	}
}

// ExecHandler streams stdout and stderr while executing an authorized command.
type ExecHandler func(context.Context, Identity, ExecRequest, io.Writer, io.Writer) (ExecResult, error)

type Server struct {
	address string
	http    *http.Server
}

// Listen starts a server on an OS-assigned IPv4 loopback port. Close it at Daemon shutdown.
func Listen(registry *Registry, handler Handler, execHandlers ...ExecHandler) (*Server, error) {
	if registry == nil {
		return nil, errors.New("an execution registry is required")
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	var execHandler ExecHandler
	if len(execHandlers) > 0 {
		execHandler = execHandlers[0]
	}
	srv := &http.Server{
		Handler:           http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { dispatch(registry, handler, execHandler, w, r) }),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		MaxHeaderBytes:    8 << 10,
		ErrorLog:          log.New(io.Discard, "", 0),
	}
	srv.SetKeepAlivesEnabled(false)
	go srv.Serve(listener)
	return &Server{address: listener.Addr().String(), http: srv}, nil
}

func (s *Server) Addr() string { return s.address }
func (s *Server) Close() error { return s.http.Close() }

func dispatchExec(registry *Registry, handler ExecHandler, w http.ResponseWriter, r *http.Request) {
	headers := r.Header.Values("Authorization")
	if len(headers) != 1 {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	handle, ok := strings.CutPrefix(headers[0], "Bearer ")
	if !ok || !validHandle(handle) {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	grant := registry.lookup(handle)
	if grant == nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	defer r.Body.Close()
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxRequest))
	decoder.DisallowUnknownFields()
	var request ExecRequest
	if err := decoder.Decode(&request); err != nil || decoder.Decode(new(any)) != io.EOF || request.Target == "" || request.Workdir == "" || len(request.Argv) == 0 || request.Argv[0] == "" {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if grant.ctx.Err() != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	if handler == nil {
		w.WriteHeader(http.StatusNotImplemented)
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	stop := context.AfterFunc(grant.ctx, cancel)
	defer stop()
	defer cancel()
	if grant.ctx.Err() != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	w.Header().Set("Content-Type", "application/x-ndjson")
	w.WriteHeader(http.StatusOK)
	response := http.NewResponseController(w)
	var writeMu sync.Mutex
	writeFrame := func(frame execFrame) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		if err := response.SetWriteDeadline(time.Now().Add(10 * time.Second)); err != nil {
			return err
		}
		defer response.SetWriteDeadline(time.Time{})
		if err := json.NewEncoder(w).Encode(frame); err != nil {
			return err
		}
		return response.Flush()
	}
	stream := func(name string) io.Writer {
		return execStreamWriter{write: func(data []byte) error {
			return writeFrame(execFrame{Type: name, Data: base64.RawStdEncoding.EncodeToString(data)})
		}}
	}
	result, err := handler(ctx, grant.identity, request, stream("stdout"), stream("stderr"))
	frame := execFrame{Type: "done"}
	if ctx.Err() != nil || grant.ctx.Err() != nil {
		// Revocation stops result delivery even if the handler obtained exit evidence.
		if result.OperationID != "" {
			frame.Result = &ExecResult{OperationID: result.OperationID, Status: ExecUnknown}
		}
		frame.Diagnostic = "command outcome is unknown"
	} else if result.valid() {
		frame.Result = &result
	}
	if frame.Diagnostic == "" && (err != nil || frame.Result == nil) {
		switch {
		case errors.Is(err, ErrForbidden):
			frame.Diagnostic = ErrForbidden.Error()
		case errors.Is(err, ErrInvalidArguments):
			frame.Diagnostic = ErrInvalidArguments.Error()
		case errors.Is(err, ErrUnavailable):
			frame.Diagnostic = ErrUnavailable.Error()
		default:
			frame.Diagnostic = "command outcome is unknown"
		}
	}
	_ = writeFrame(frame)
}

type execStreamWriter struct {
	write func([]byte) error
}

func (w execStreamWriter) Write(data []byte) (int, error) {
	written := 0
	for len(data) > 0 {
		n := len(data)
		if n > 32*1024 {
			n = 32 * 1024
		}
		if err := w.write(data[:n]); err != nil {
			return written, err
		}
		written += n
		data = data[n:]
	}
	return written, nil
}

func dispatch(registry *Registry, handler Handler, execHandler ExecHandler, w http.ResponseWriter, r *http.Request) {
	if r.URL.RequestURI() == execPath && r.Method == http.MethodPost {
		dispatchExec(registry, execHandler, w, r)
		return
	}
	if r.URL.RequestURI() != callPath || r.Method != http.MethodPost {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	headers := r.Header.Values("Authorization")
	if len(headers) != 1 {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	handle, ok := strings.CutPrefix(headers[0], "Bearer ")
	if !ok || !validHandle(handle) {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	grant := registry.lookup(handle)
	if grant == nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	defer r.Body.Close()
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxRequest))
	decoder.DisallowUnknownFields()
	var request Request
	if err := decoder.Decode(&request); err != nil || !request.Operation.valid() || request.Operation == EnvExec || decoder.Decode(new(any)) != io.EOF || !validFiles(request) {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if grant.ctx.Err() != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	if handler == nil {
		w.WriteHeader(http.StatusNotImplemented)
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	stop := context.AfterFunc(grant.ctx, cancel)
	defer stop()
	defer cancel()
	if grant.ctx.Err() != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	result, err := handler(ctx, grant.identity, request)
	var lspError LSPQueryError
	switch {
	case grant.ctx.Err() != nil:
		w.WriteHeader(http.StatusUnauthorized)
	case errors.Is(err, ErrAuthorityUnavailable):
		w.WriteHeader(http.StatusServiceUnavailable)
	case errors.Is(err, ErrUnavailable):
		w.WriteHeader(http.StatusNotImplemented)
	case errors.Is(err, ErrInvalidArguments):
		w.WriteHeader(http.StatusBadRequest)
	case errors.Is(err, ErrForbidden):
		w.WriteHeader(http.StatusForbidden)
	case request.Operation.IsLSPQuery() && errors.As(err, &lspError) && len(lspError) > 0 && len(lspError) <= maxLSPDiagnostic:
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		w.WriteHeader(http.StatusUnprocessableEntity)
		_, _ = io.WriteString(w, string(lspError))
	case request.Operation.IsLSPQuery() && err == nil && len(result) > maxResponse:
		w.WriteHeader(http.StatusRequestEntityTooLarge)
	case err != nil || len(result) > maxResponse || !json.Valid(result):
		w.WriteHeader(http.StatusInternalServerError)
	default:
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(result)
	}
}

// Call presents the bearer only to a literal loopback IP, without proxies or redirects.
func Call(ctx context.Context, addr, handle string, request Request) (json.RawMessage, error) {
	if !validHandle(handle) || !validAddress(addr) {
		return nil, ErrExecutionRequired
	}
	body, err := json.Marshal(request)
	if err != nil || len(body) > maxRequest {
		return nil, errors.New("invalid local execution request")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://"+addr+callPath, bytes.NewReader(body))
	if err != nil {
		return nil, errors.New("invalid local execution endpoint")
	}
	req.Header.Set("Authorization", "Bearer "+handle)
	req.Header.Set("Content-Type", "application/json")
	response, err := ipcClient.Do(req)
	if err != nil {
		return nil, errors.New("could not reach the local Agent execution; run this command inside an active Agent execution")
	}
	defer response.Body.Close()
	switch response.StatusCode {
	case http.StatusOK:
		result, err := io.ReadAll(io.LimitReader(response.Body, maxResponse+1))
		if err != nil || len(result) > maxResponse || !json.Valid(result) {
			return nil, errors.New("invalid local execution response")
		}
		return json.RawMessage(result), nil
	case http.StatusUnauthorized:
		return nil, ErrExecutionRequired
	case http.StatusForbidden:
		return nil, ErrForbidden
	case http.StatusBadRequest:
		return nil, ErrInvalidArguments
	case http.StatusNotImplemented:
		return nil, ErrUnavailable
	case http.StatusServiceUnavailable:
		return nil, ErrAuthorityUnavailable
	case http.StatusUnprocessableEntity:
		if request.Operation.IsLSPQuery() {
			message, err := io.ReadAll(io.LimitReader(response.Body, maxLSPDiagnostic+1))
			if err == nil && len(message) > 0 && len(message) <= maxLSPDiagnostic {
				return nil, LSPQueryError(message)
			}
		}
	case http.StatusRequestEntityTooLarge:
		if request.Operation.IsLSPQuery() {
			return nil, errors.New("LSP query result exceeds the local execution response limit")
		}
	}
	return nil, errors.New("local execution request failed")
}

// CallExec streams an authorized execution's output to the supplied writers.
func CallExec(ctx context.Context, addr, handle string, request ExecRequest, stdout, stderr io.Writer) (ExecResult, error) {
	if !validHandle(handle) || !validAddress(addr) {
		return ExecResult{}, ErrExecutionRequired
	}
	if request.Target == "" || request.Workdir == "" || len(request.Argv) == 0 || request.Argv[0] == "" {
		return ExecResult{}, ErrInvalidArguments
	}
	body, err := json.Marshal(request)
	if err != nil || len(body) > maxRequest {
		return ExecResult{}, errors.New("invalid local execution request")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://"+addr+execPath, bytes.NewReader(body))
	if err != nil {
		return ExecResult{}, errors.New("invalid local execution endpoint")
	}
	req.Header.Set("Authorization", "Bearer "+handle)
	req.Header.Set("Content-Type", "application/json")
	response, err := ipcClient.Do(req)
	if err != nil {
		return ExecResult{}, errors.New("could not reach the local Agent execution; run this command inside an active Agent execution")
	}
	defer response.Body.Close()
	switch response.StatusCode {
	case http.StatusUnauthorized:
		return ExecResult{}, ErrExecutionRequired
	case http.StatusForbidden:
		return ExecResult{}, ErrForbidden
	case http.StatusBadRequest:
		return ExecResult{}, ErrInvalidArguments
	case http.StatusNotImplemented:
		return ExecResult{}, ErrUnavailable
	case http.StatusOK:
	default:
		return ExecResult{}, errors.New("local execution request failed")
	}
	decoder := json.NewDecoder(response.Body)
	var result ExecResult
	finished := false
	for {
		var frame execFrame
		if err := decoder.Decode(&frame); err == io.EOF {
			break
		} else if err != nil {
			return ExecResult{}, errors.New("invalid local execution response")
		}
		if finished {
			return ExecResult{}, errors.New("invalid local execution response")
		}
		if frame.Type == "stdout" || frame.Type == "stderr" {
			data, err := base64.RawStdEncoding.DecodeString(frame.Data)
			if err != nil {
				return ExecResult{}, errors.New("invalid local execution response")
			}
			writer := stdout
			if frame.Type == "stderr" {
				writer = stderr
			}
			if writer == nil {
				writer = io.Discard
			}
			if _, err := writer.Write(data); err != nil {
				return ExecResult{}, err
			}
			continue
		}
		if frame.Type != "done" || (frame.Result == nil && frame.Diagnostic == "") {
			return ExecResult{}, errors.New("invalid local execution response")
		}
		if frame.Result != nil {
			if !frame.Result.valid() {
				return ExecResult{}, errors.New("invalid local execution response")
			}
			result = *frame.Result
		}
		finished = true
		if frame.Diagnostic != "" {
			return result, errors.New(frame.Diagnostic)
		}
	}
	if !finished {
		return ExecResult{}, errors.New("local execution ended without a result")
	}
	return result, nil
}

type execFrame struct {
	Type       string      `json:"type"`
	Data       string      `json:"data,omitempty"`
	Result     *ExecResult `json:"result,omitempty"`
	Diagnostic string      `json:"diagnostic,omitempty"`
}

var ipcClient = &http.Client{
	Transport: &http.Transport{
		DialContext:            (&net.Dialer{Timeout: 5 * time.Second}).DialContext,
		DisableKeepAlives:      true,
		MaxResponseHeaderBytes: 8 << 10,
	},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func validFiles(request Request) bool {
	if len(request.Files) == 0 {
		return true
	}
	if request.Operation != PluginCall || len(request.Files) > 64 {
		return false
	}
	for key, path := range request.Files {
		if key == "" || len(key) > 256 || !filepath.IsAbs(path) || len(path) > 4096 {
			return false
		}
	}
	return true
}

func validAddress(value string) bool {
	addr, err := netip.ParseAddrPort(value)
	return err == nil && addr.Port() != 0 && addr.Addr().Zone() == "" && addr.Addr().Unmap().IsLoopback()
}
