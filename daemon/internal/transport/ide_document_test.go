package transport

import (
	"bytes"
	"context"
	"net/http"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

func TestIDEMuxTypedDocumentMetadata(t *testing.T) {
	for _, tc := range []struct {
		name, path, origin, static string
		valid                      bool
	}{
		{"valid", "/?folder=abc", "https://studio.example:8443", "/ide-static/4.123.0", true},
		{"missing-static-base", "/", "https://studio.example", "", false},
		{"origin-injection", "/", "https://studio.example\r\nExtra: value", "/ide-static/4.123.0", false},
		{"origin-credentials", "/", "https://name@studio.example", "/ide-static/4.123.0", false},
		{"origin-path", "/", "https://studio.example/", "/ide-static/4.123.0", false},
		{"origin-query", "/", "https://studio.example?", "/ide-static/4.123.0", false},
		{"invalid-scheme", "/", "ws://studio.example", "/ide-static/4.123.0", false},
		{"static-traversal", "/", "https://studio.example", "/ide-static/../asset", false},
		{"static-injection", "/", "https://studio.example", "/ide-static/4.123.0\r\nExtra: value", false},
		{"non-document", "/resource", "https://studio.example", "/ide-static/4.123.0", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			request := &protocol.IdeStreamOpen{ViewId: muxInteropView, BindingEpoch: 42, Method: http.MethodGet,
				PathAndQuery: tc.path, StudioOrigin: proto.String(tc.origin),
				Headers: []*protocol.IdeStreamHeader{{Name: "x-kK-studio-Origin", Values: []string{"browser"}}}}
			if tc.static != "" {
				request.StaticBase = proto.String(tc.static)
			}
			payload, err := proto.Marshal(request)
			if err != nil {
				t.Fatal(err)
			}
			_, in := openIDETestStream(t, ctx, "ide-http", payload)
			_, _, doc, err := readIDEMuxRequest(in)
			if !tc.valid {
				if err == nil {
					t.Fatal("invalid typed document metadata was accepted")
				}
				return
			}
			if err != nil || doc == nil || doc.StudioOrigin != tc.origin || doc.StaticBase != tc.static || len(doc.Headers) != 0 {
				t.Fatal("typed fields were not separated from the browser headers")
			}
		})
	}
}

func TestIDEMuxHTTPRejectsLegacyTypeAndWebSocketMetadata(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	request := &protocol.IdeStreamOpen{
		ViewId: muxInteropView, BindingEpoch: 42, Method: http.MethodGet, PathAndQuery: "/",
		ContentLength: proto.Int64(0),
	}
	payload, err := proto.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	_, legacy := openIDETestStream(t, ctx, "ide", payload)
	if _, _, _, err := readIDEMuxRequest(legacy); err == nil {
		t.Fatal("accepted legacy IDE stream type")
	}
	request.Websocket = true
	payload, err = proto.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	_, websocket := openIDETestStream(t, ctx, "ide-http", payload)
	if _, _, _, err := readIDEMuxRequest(websocket); err == nil {
		t.Fatal("accepted WebSocket metadata on an HTTP IDE stream")
	}
}

func TestIDEMuxResponseDoesNotForwardStudioHeaders(t *testing.T) {
	var output bytes.Buffer
	headers := http.Header{"x-kk-studio-management-token": {"fixture"}, "Content-Type": {"text/html"}}
	if err := writeIDEMuxResponse(&output, http.StatusOK, headers); err != nil {
		t.Fatal(err)
	}
	payload, err := protocol.ReadFrame(&output)
	if err != nil {
		t.Fatal(err)
	}
	var resp protocol.IdeStreamResponse
	if err := proto.Unmarshal(payload, &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Headers) != 1 || resp.Headers[0].Name != "Content-Type" {
		t.Fatal("unexpected headers in browser response")
	}
}
