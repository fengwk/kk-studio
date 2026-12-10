package transport

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const maxIDEMetadataBytes = 32 * 1024

// serveIDEMuxStream handles one OPEN dispatched by a registered, READY session. ctx must be
// cancelled when the session or exchange is torn down, including while an upstream is idle.
func serveIDEMuxStream(ctx context.Context, stream *mux.Stream, resolver ViewResolver, client *http.Client) {
	request, length, document, err := readIDEMuxRequest(stream)
	if err != nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	stopParent := context.AfterFunc(ctx, func() { _ = stream.Close() })
	defer stopParent()
	ctx = stream.Context()
	if resolver == nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	var up ViewUpstream
	if document != nil {
		docResolver, ok := resolver.(ideDocumentResolver)
		if !ok {
			_ = stream.Reset(mux.RefusedStream)
			return
		}
		up, err = docResolver.ResolveIDEDocument(ctx, *document)
	} else {
		up, err = resolver.ResolveView(ctx, request)
	}
	if err != nil {
		code := mux.RefusedStream
		if resolverStatus(err) == http.StatusNotFound {
			code = mux.Unauthorized
		}
		_ = stream.Reset(code)
		return
	}
	if up.Release != nil {
		defer up.Release()
	}
	ctx, upstreamCancel := upstreamContext(ctx, up.Context)
	defer upstreamCancel()
	stop := context.AfterFunc(ctx, func() { _ = stream.Close() })
	defer stop()
	if err := validateViewUpstream(up); err != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	if err := stream.Accept(nil); err != nil {
		return
	}
	if request.Mode == "websocket" {
		finishIDEMuxStream(stream, proxyIDEMuxWebSocket(ctx, stream, request, up))
		return
	}
	finishIDEMuxStream(stream, proxyIDEMuxHTTP(ctx, stream, request, length, up, client))
}

func finishIDEMuxStream(stream *mux.Stream, err error) {
	if err != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	_ = stream.CloseWrite()
}

func proxyIDEMuxHTTP(ctx context.Context, stream *mux.Stream, request ViewRequest, length int64, up ViewUpstream, client *http.Client) error {
	var body io.Reader
	if length != 0 {
		// The upstream HTTP client owns the request body, not the bidirectional Mux stream.
		body = io.NopCloser(stream)
	}
	// The resolver supplies the sanitized upstream headers. Do not append unchecked originals.
	req, err := newIDEUpstreamRequest(ctx, request.Method, nil, body, up)
	if err != nil {
		return writeIDEMuxResponse(stream, http.StatusBadRequest, nil, false)
	}
	req.ContentLength = length
	resp, err := client.Do(req)
	if err != nil {
		return writeIDEMuxResponse(stream, http.StatusBadGateway, nil, false)
	}
	defer resp.Body.Close()
	return copyIDEMuxHTTPResponse(stream, resp)
}

func copyIDEMuxHTTPResponse(stream *mux.Stream, resp *http.Response) error {
	if err := writeIDEMuxResponse(stream, resp.StatusCode, cloneEndToEndHeaders(resp.Header), false); err != nil {
		return err
	}
	_, err := io.Copy(stream, resp.Body)
	return err
}

func proxyIDEMuxWebSocket(ctx context.Context, stream *mux.Stream, request ViewRequest, up ViewUpstream) error {
	addr := net.JoinHostPort(strings.Trim(up.Host, "[]"), strconv.Itoa(up.Port))
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", addr)
	if err != nil {
		return writeIDEMuxResponse(stream, http.StatusBadGateway, nil, false)
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	req := (&http.Request{Method: request.Method, Header: request.Headers}).WithContext(ctx)
	if err := writeUpgradeRequest(conn, req, up, addr); err != nil {
		return writeIDEMuxResponse(stream, http.StatusBadGateway, nil, false)
	}
	reader := bufio.NewReader(conn)
	resp, err := http.ReadResponse(reader, req)
	if err != nil {
		return writeIDEMuxResponse(stream, http.StatusBadGateway, nil, false)
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		defer resp.Body.Close()
		return copyIDEMuxHTTPResponse(stream, resp)
	}
	if err := writeIDEMuxResponse(stream, resp.StatusCode, resp.Header, true); err != nil {
		return err
	}
	return bridgeIDEMuxWebSocket(stream, conn.(*net.TCPConn), reader)
}

func bridgeIDEMuxWebSocket(stream *mux.Stream, conn *net.TCPConn, reader io.Reader) error {
	errs := make(chan error, 2)
	go func() {
		_, err := io.Copy(conn, stream)
		if err == nil {
			err = conn.CloseWrite()
		}
		errs <- err
	}()
	go func() {
		_, err := io.Copy(stream, reader)
		if err == nil {
			err = stream.CloseWrite()
		}
		errs <- err
	}()
	first := <-errs
	if first != nil {
		_ = stream.Reset(mux.InternalError)
		_ = conn.Close()
	}
	second := <-errs
	if first != nil {
		return first
	}
	return second
}

// readIDEMuxRequest validates OPEN metadata before the caller consults the authoritative view
// resolver and acknowledges the stream. ContentLength is -1 for an unknown HTTP body size.
func readIDEMuxRequest(stream *mux.Stream) (ViewRequest, int64, *IDEDocumentRequest, error) {
	if stream.Type() != "ide" || stream.Priority() != 1 {
		return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE stream type or priority")
	}
	payload := stream.Params()
	var req protocol.IdeStreamOpen
	if len(payload) == 0 || len(payload) > maxIDEMetadataBytes || proto.Unmarshal(payload, &req) != nil {
		return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE request metadata")
	}
	if !ideUUID.MatchString(req.ViewId) || req.BindingEpoch <= 0 || !validHeaderName(req.Method) || validateUpstreamPath(req.PathAndQuery) != nil {
		return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE request identity, method or path")
	}
	length := int64(-1)
	if req.ContentLength != nil {
		length = *req.ContentLength
		if length < 0 {
			return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE request body length")
		}
	}
	mode := "http"
	if req.Websocket {
		if req.Method != http.MethodGet || length > 0 {
			return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE WebSocket request")
		}
		mode = "websocket"
	}
	headers := make(http.Header, len(req.Headers))
	for _, header := range req.Headers {
		if !validHeaderName(header.Name) {
			return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE request header name")
		}
		for _, value := range header.Values {
			if hasUnsafeHeaderCharacter(value) {
				return ViewRequest{}, 0, nil, fmt.Errorf("invalid IDE request header value")
			}
			if !isStudioIDEHeader(header.Name) {
				headers.Add(header.Name, value)
			}
		}
	}
	request := ViewRequest{ViewID: req.ViewId, BindingEpoch: req.BindingEpoch, Mode: mode, Method: req.Method, Path: req.PathAndQuery, Headers: headers}
	// The legacy Java "ide" caller has not yet moved document metadata to the typed fields.
	if req.StudioOrigin == nil && req.StaticBase == nil {
		return request, length, nil, nil
	}
	doc := IDEDocumentRequest{ViewRequest: request, StudioOrigin: req.GetStudioOrigin(), StaticBase: req.GetStaticBase()}
	if err := doc.ValidateIDEHeaders(); err != nil {
		return ViewRequest{}, 0, nil, err
	}
	return request, length, &doc, nil
}

// writeIDEMuxResponse sends application response metadata before any response body bytes.
// In particular, a successful Mux OPEN is not a successful HTTP or WebSocket request.
func writeIDEMuxResponse(out io.Writer, status int, headers http.Header, upgraded bool) error {
	if upgraded && status != http.StatusSwitchingProtocols || !upgraded && (status < 200 || status > 599) {
		return fmt.Errorf("invalid IDE response status")
	}
	response := &protocol.IdeStreamResponse{Status: uint32(status), WebsocketAccepted: upgraded}
	for name, values := range headers {
		if !isStudioIDEHeader(name) {
			response.Headers = append(response.Headers, &protocol.IdeStreamHeader{Name: name, Values: values})
		}
	}
	if proto.Size(response) > maxIDEMetadataBytes {
		return fmt.Errorf("IDE response metadata is too large")
	}
	payload, err := proto.Marshal(response)
	if err != nil {
		return err
	}
	return protocol.WriteFrame(out, payload)
}
