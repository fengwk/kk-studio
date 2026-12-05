package executionipc

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"path/filepath"
	"strings"
	"time"
)

const (
	callPath    = "/v1/call"
	maxRequest  = 1 << 20
	maxResponse = 4 << 20
)

var (
	ErrExecutionRequired = errors.New("run this command inside an Agent execution with a valid execution handle")
	ErrForbidden         = errors.New("this operation is not permitted in the current Agent execution")
	ErrUnavailable       = errors.New("this operation is not available yet")
	ErrInvalidArguments  = errors.New("invalid execution command arguments")
)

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

type Server struct {
	address string
	http    *http.Server
}

// Listen starts a server on an OS-assigned IPv4 loopback port. Close it at Daemon shutdown.
func Listen(registry *Registry, handler Handler) (*Server, error) {
	if registry == nil {
		return nil, errors.New("an execution registry is required")
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	srv := &http.Server{
		Handler:           http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { dispatch(registry, handler, w, r) }),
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

func dispatch(registry *Registry, handler Handler, w http.ResponseWriter, r *http.Request) {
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
	if err := decoder.Decode(&request); err != nil || !request.Operation.valid() || decoder.Decode(new(any)) != io.EOF || !validFiles(request) {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if grant.ctx.Err() != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	if _, allowed := grant.allowed[request.Operation]; !allowed {
		w.WriteHeader(http.StatusForbidden)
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
	switch {
	case grant.ctx.Err() != nil:
		w.WriteHeader(http.StatusUnauthorized)
	case errors.Is(err, ErrUnavailable):
		w.WriteHeader(http.StatusNotImplemented)
	case errors.Is(err, ErrInvalidArguments):
		w.WriteHeader(http.StatusBadRequest)
	case errors.Is(err, ErrForbidden):
		w.WriteHeader(http.StatusForbidden)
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
	default:
		return nil, errors.New("local execution request failed")
	}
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
