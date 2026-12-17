package transport

import (
	"context"
	"fmt"
	"io"
	"net/http"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const maxIDEMetadataBytes = 32 * 1024

// IDEHTTPHandler binds the IDE resource resolver to the daemon HTTP client.
func (c *ControlConnection) IDEHTTPHandler(resolver ViewResolver) func(context.Context, *mux.Stream) {
	return func(ctx context.Context, stream *mux.Stream) { serveIDEMuxStream(ctx, stream, resolver, c.client) }
}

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
		return writeIDEMuxResponse(stream, http.StatusBadRequest, nil)
	}
	req.ContentLength = length
	resp, err := client.Do(req)
	if err != nil {
		return writeIDEMuxResponse(stream, http.StatusBadGateway, nil)
	}
	defer resp.Body.Close()
	return copyIDEMuxHTTPResponse(stream, resp)
}

func copyIDEMuxHTTPResponse(stream *mux.Stream, resp *http.Response) error {
	if err := writeIDEMuxResponse(stream, resp.StatusCode, cloneEndToEndHeaders(resp.Header)); err != nil {
		return err
	}
	_, err := io.Copy(stream, resp.Body)
	return err
}

// readIDEMuxRequest validates OPEN metadata before the caller consults the authoritative view
// resolver and acknowledges the stream. ContentLength is -1 for an unknown HTTP body size.
func readIDEMuxRequest(stream *mux.Stream) (ViewRequest, int64, *IDEDocumentRequest, error) {
	if stream.Type() != "ide-http" || stream.Priority() != 1 {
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
	request := ViewRequest{ViewID: req.ViewId, BindingEpoch: req.BindingEpoch, Mode: "http", Method: req.Method, Path: req.PathAndQuery, Headers: headers}
	// Only authorized document GET requests carry studio_origin and static_base.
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
// A successful Mux OPEN is not a successful HTTP request.
func writeIDEMuxResponse(out io.Writer, status int, headers http.Header) error {
	if status < 200 || status > 599 {
		return fmt.Errorf("invalid IDE response status")
	}
	response := &protocol.IdeStreamResponse{Status: uint32(status)}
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
