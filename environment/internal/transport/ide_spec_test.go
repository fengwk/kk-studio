package transport

import (
	"net/http"
	"testing"
)

// Verify that only validated loopback IDE destinations and metadata are accepted.
func TestMuxIDEUpstreamValidation(t *testing.T) {
	base := ViewUpstream{Host: "127.0.0.1", Port: 8080, Path: "/base", Headers: make(http.Header), Cookie: "session=ok", Protocols: []string{"chat"}}
	for _, host := range []string{"127.0.0.1", "127.1.2.3", "::1", "[::1]"} {
		upstream := base
		upstream.Host = host
		if err := validateViewUpstream(upstream); err != nil {
			t.Errorf("loopback host %q rejected: %v", host, err)
		}
	}
	for _, host := range []string{"localhost", "192.168.1.1", "10.0.0.1", "::ffff:127.0.0.1"} {
		upstream := base
		upstream.Host = host
		if err := validateViewUpstream(upstream); err == nil {
			t.Errorf("non-numeric-loopback host %q accepted", host)
		}
	}
	for _, port := range []int{-1, 0, 65536} {
		upstream := base
		upstream.Port = port
		if err := validateViewUpstream(upstream); err == nil {
			t.Errorf("invalid port %d accepted", port)
		}
	}
	for _, path := range []string{"", "no-leading-slash", "//host/path", "/bad\x00path"} {
		upstream := base
		upstream.Path = path
		if err := validateViewUpstream(upstream); err == nil {
			t.Errorf("invalid path %q accepted", path)
		}
	}
	for name, values := range map[string][]string{"bad name": {"value"}, "X-Test": {"bad\x00value"}} {
		upstream := base
		upstream.Headers = http.Header{name: values}
		if err := validateViewUpstream(upstream); err == nil {
			t.Errorf("invalid header %q accepted", name)
		}
	}
	base.Cookie = "bad\x00cookie"
	if err := validateViewUpstream(base); err == nil {
		t.Fatal("invalid cookie accepted")
	}
}
