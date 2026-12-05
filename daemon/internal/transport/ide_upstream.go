package transport

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

var ideUUID = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

func resolverStatus(err error) int {
	var coded interface{ ErrorCode() string }
	if errors.As(err, &coded) {
		switch coded.ErrorCode() {
		case "VIEW_GONE":
			return http.StatusNotFound
		case "UNAVAILABLE":
			return http.StatusServiceUnavailable
		}
	}
	return http.StatusBadGateway
}

func upstreamContext(parent, upstream context.Context) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithCancel(parent)
	if upstream == nil {
		return ctx, cancel
	}
	stop := context.AfterFunc(upstream, cancel)
	return ctx, func() { stop(); cancel() }
}

func validateViewUpstream(up ViewUpstream) error {
	if !isLoopbackUpstream(up.Host, up.Port) {
		return fmt.Errorf("invalid loopback upstream")
	}
	if err := validateUpstreamPath(up.Path); err != nil {
		return err
	}
	for k, values := range up.Headers {
		if !validHeaderName(k) {
			return fmt.Errorf("invalid upstream header")
		}
		for _, v := range values {
			if hasUnsafeHeaderCharacter(v) {
				return fmt.Errorf("invalid upstream header")
			}
		}
	}
	if hasUnsafeHeaderCharacter(up.Cookie) {
		return fmt.Errorf("invalid upstream cookie")
	}
	for _, p := range up.Protocols {
		if !validHeaderName(p) {
			return fmt.Errorf("invalid protocol")
		}
	}
	return nil
}

func isLoopbackUpstream(upstreamHost string, port int) bool {
	host := upstreamHost
	if strings.HasPrefix(host, "[") && strings.HasSuffix(host, "]") {
		host = host[1 : len(host)-1]
	}
	ip := net.ParseIP(host)
	loopback := host == "::1" || ip != nil && !strings.Contains(host, ":") && ip.To4() != nil && ip.IsLoopback()
	return loopback && port >= 1 && port <= 65535
}

func validateUpstreamPath(path string) error {
	if path == "" || !strings.HasPrefix(path, "/") || strings.HasPrefix(path, "//") || hasUnsafeHeaderCharacter(path) {
		return fmt.Errorf("invalid upstream path")
	}
	return nil
}

func hasUnsafeHeaderCharacter(s string) bool {
	for _, r := range s {
		if r < 0x20 || r == 0x7f {
			return true
		}
	}
	return false
}

func validHeaderName(s string) bool {
	if s == "" {
		return false
	}
	for _, c := range s {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || strings.ContainsRune("!#$%&'*+-.^_`|~", c)) {
			return false
		}
	}
	return true
}

type ideUpstreamAddressKey struct{}

func newIDEUpstreamRequest(ctx context.Context, method string, headers http.Header, body io.Reader, up ViewUpstream) (*http.Request, error) {
	addr := net.JoinHostPort(strings.Trim(up.Host, "[]"), strconv.Itoa(up.Port))
	ctx = context.WithValue(ctx, ideUpstreamAddressKey{}, addr)
	req, err := http.NewRequestWithContext(ctx, method, "http://"+addr+up.Path, body)
	if err != nil || req.URL.Host != addr {
		return nil, fmt.Errorf("invalid IDE request")
	}
	req.Header = cloneEndToEndHeaders(headers)
	for k, vals := range up.Headers {
		for _, v := range vals {
			req.Header.Add(k, v)
		}
	}
	req.Header.Del("Content-Length")
	if up.Cookie != "" {
		req.Header.Set("Cookie", up.Cookie)
	}
	return req, nil
}

func cloneEndToEndHeaders(src http.Header) http.Header {
	dst := make(http.Header)
	for k, v := range src {
		if !isHopHeader(k, src) && !strings.EqualFold(k, "Host") {
			dst[k] = append([]string(nil), v...)
		}
	}
	return dst
}

func isHopHeader(name string, h http.Header) bool {
	switch strings.ToLower(name) {
	case "connection", "proxy-connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade":
		return true
	}
	for _, v := range h.Values("Connection") {
		for _, token := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(token), name) {
				return true
			}
		}
	}
	return false
}

func writeUpgradeRequest(upstream io.Writer, r *http.Request, up ViewUpstream, addr string) error {
	req, err := http.NewRequestWithContext(r.Context(), http.MethodGet, "http://"+addr+up.Path, nil)
	if err != nil {
		return err
	}
	req.Host = addr
	req.Header = cloneEndToEndHeaders(up.Headers)
	req.Header.Del("Host")
	req.Header.Set("Connection", "Upgrade")
	req.Header.Set("Upgrade", "websocket")
	if up.Cookie != "" {
		req.Header.Set("Cookie", up.Cookie)
	}
	for _, name := range []string{"Sec-WebSocket-Key", "Sec-WebSocket-Version", "Sec-WebSocket-Protocol", "Sec-WebSocket-Extensions"} {
		if values := r.Header.Values(name); len(values) > 0 {
			req.Header[http.CanonicalHeaderKey(name)] = append([]string(nil), values...)
		}
	}
	if len(up.Protocols) > 0 && req.Header.Get("Sec-WebSocket-Protocol") == "" {
		req.Header.Set("Sec-WebSocket-Protocol", strings.Join(up.Protocols, ", "))
	}
	return req.Write(upstream)
}
