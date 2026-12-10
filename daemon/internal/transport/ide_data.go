package transport

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

const ideDataOpenTimeout = 10 * time.Second

// serveIDEDataMuxStream serves one individually authorized IDE stream. The caller's context
// must be canceled when that authorization ends, independently of the current IDE binding.
func serveIDEDataMuxStream(ctx context.Context, stream *mux.Stream, resolver ViewResolver) {
	request, err := readIDEDataRequest(stream)
	if err != nil || resolver == nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	stopAuth := context.AfterFunc(ctx, func() { _ = stream.Close() })
	defer stopAuth()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stopPeer := context.AfterFunc(stream.Context(), cancel)
	defer stopPeer()
	deadline := time.Now().Add(ideDataOpenTimeout)
	finishOpen := time.AfterFunc(time.Until(deadline), func() {
		_ = stream.Reset(mux.RefusedStream)
		cancel()
	})
	defer finishOpen.Stop()
	// The resolver retains its input context for the entire stream, not just for OPEN.
	up, err := resolver.ResolveView(ctx, request)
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
	ctx, cancelBinding := upstreamContext(ctx, up.Context)
	defer cancelBinding()
	stopBinding := context.AfterFunc(ctx, func() { _ = stream.Close() })
	defer stopBinding()

	expectedPath := "/__kk/ide/view/" + request.ViewID + "/" + strconv.FormatInt(request.BindingEpoch, 10) + request.Path
	if up.Host != "127.0.0.1" || up.Path != expectedPath || up.Cookie == "" || validateViewUpstream(up) != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp4", net.JoinHostPort(up.Host, strconv.Itoa(up.Port)))
	if err != nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	defer conn.Close()
	stopConn := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stopConn()
	if err := conn.SetDeadline(deadline); err != nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	reader, err := upgradeIDEData(ctx, conn, up)
	if err != nil || ctx.Err() != nil || stream.Context().Err() != nil ||
		up.Context != nil && up.Context.Err() != nil || !time.Now().Before(deadline) {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if err := stream.Accept(nil); err != nil {
		return
	}
	if !finishOpen.Stop() {
		return
	}
	if err := conn.SetDeadline(time.Time{}); err != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	// Mux cancels Stream.Context on graceful retirement too, possibly with DATA still
	// buffered. Once the upstream has sent FIN, let the write pump drain those bytes.
	// Authorization and binding cancellation still interrupt both pumps in that phase.
	bridgeIDEData(stream, conn.(*net.TCPConn), reader, stopPeer)
}

func readIDEDataRequest(stream *mux.Stream) (ViewRequest, error) {
	invalid := fmt.Errorf("invalid IDE data OPEN metadata")
	if stream.Type() != "ide-data" || stream.Priority() != 1 {
		return ViewRequest{}, invalid
	}
	payload := stream.Params()
	if protocol.ValidateJSON(payload, protocol.JSONLimits{MaxBytes: maxIDEMetadataBytes, MaxNestingDepth: 1}) != nil {
		return ViewRequest{}, invalid
	}
	var fields map[string]any
	if json.Unmarshal(payload, &fields) != nil || len(fields) != 4 {
		return ViewRequest{}, invalid
	}
	viewID, _ := fields["viewId"].(string)
	epoch, _ := fields["bindingEpoch"].(string)
	token, _ := fields["reconnectionToken"].(string)
	reconnect, ok := fields["reconnect"].(bool)
	bindingEpoch, err := strconv.ParseInt(epoch, 10, 64)
	if !ok || err != nil || bindingEpoch <= 0 || strconv.FormatInt(bindingEpoch, 10) != epoch ||
		!ideUUID.MatchString(viewID) || !ideUUID.MatchString(token) {
		return ViewRequest{}, invalid
	}
	query := url.Values{
		"reconnectionToken": {token}, "reconnection": {strconv.FormatBool(reconnect)}, "skipWebSocketFrames": {"true"},
	}
	return ViewRequest{ViewID: viewID, BindingEpoch: bindingEpoch, Mode: "websocket", Method: http.MethodGet, Path: "/?" + query.Encode()}, nil
}

func upgradeIDEData(ctx context.Context, conn net.Conn, up ViewUpstream) (*bufio.Reader, error) {
	// No browser header or resolver-provided HTTP document metadata belongs on this upgrade.
	up.Headers = nil
	up.Protocols = nil
	req, err := newIDEUpstreamRequest(ctx, http.MethodGet, nil, nil, up)
	if err != nil {
		return nil, err
	}
	var nonce [16]byte
	rand.Read(nonce[:])
	key := base64.StdEncoding.EncodeToString(nonce[:])
	req.Header.Set("Connection", "Upgrade")
	req.Header.Set("Upgrade", "websocket")
	req.Header.Set("Sec-WebSocket-Version", "13")
	req.Header.Set("Sec-WebSocket-Key", key)
	if err := req.Write(conn); err != nil {
		return nil, err
	}
	reader := bufio.NewReader(conn)
	resp, err := http.ReadResponse(reader, req)
	if err != nil {
		return nil, err
	}
	// RFC 6455 uses SHA-1 here as a protocol fingerprint, not for authentication.
	accept := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	values := resp.Header.Values("Sec-WebSocket-Accept")
	upgrades := resp.Header.Values("Upgrade")
	if resp.StatusCode != http.StatusSwitchingProtocols || !resp.ProtoAtLeast(1, 1) || !hasUpgradeConnection(resp.Header) ||
		len(upgrades) != 1 || !strings.EqualFold(upgrades[0], "websocket") || len(values) != 1 || values[0] != base64.StdEncoding.EncodeToString(accept[:]) ||
		len(resp.Header.Values("Sec-WebSocket-Extensions")) != 0 || len(resp.Header.Values("Sec-WebSocket-Protocol")) != 0 {
		return nil, fmt.Errorf("invalid local IDE upgrade response")
	}
	return reader, nil
}

func hasUpgradeConnection(headers http.Header) bool {
	for _, value := range headers.Values("Connection") {
		for _, token := range strings.Split(value, ",") {
			if strings.EqualFold(strings.TrimSpace(token), "upgrade") {
				return true
			}
		}
	}
	return false
}

func bridgeIDEData(stream *mux.Stream, conn *net.TCPConn, reader io.Reader, stopPeer func() bool) {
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
			stopPeer()
			err = stream.CloseWrite()
		}
		errs <- err
	}()
	if err := <-errs; err != nil {
		_ = stream.Reset(mux.InternalError)
		_ = conn.Close()
		<-errs
		return
	}
	if err := <-errs; err != nil {
		_ = stream.Reset(mux.InternalError)
	}
}
