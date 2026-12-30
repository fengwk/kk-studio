package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestResourceDownload(t *testing.T) {
	const uri = "resource://files/550e8400-e29b-41d4-a716-446655440000"
	const response = `{"path":"/work/tmp/resource.pdf","mediaType":"application/pdf","sizeBytes":3}`
	identity := executionipc.Identity{ExecutionID: 1, ControlID: 2, CWD: "/work"}
	forward := func(ctx context.Context, got executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if got != identity || req.Operation != executionipc.ResourceDownload || len(req.Args) != 1 || req.Args[0] != uri {
			t.Fatal("unexpected forward")
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		return json.RawMessage(response), nil
	}
	handler := executionTools(forward, nil, nil, nil, nil, nil)
	request := executionipc.Request{Operation: executionipc.ResourceDownload}
	for _, args := range [][]string{nil, {uri, "out"}, {uri + "?q"}, {strings.ToUpper(uri)}, {"file:///tmp/x"}, {"https://example.org"}} {
		request.Args = args
		if _, err := handler(t.Context(), identity, request); !errors.Is(err, executionipc.ErrInvalidArguments) {
			t.Fatal("invalid input not rejected")
		}
	}
	request.Args = []string{uri}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if data, err := handler(ctx, identity, request); !errors.Is(err, context.Canceled) || data != nil {
		t.Fatal("cancelled download returned a result")
	}
	data, err := handler(t.Context(), identity, request)
	for mode, want := range map[bool]string{true: response + "\n", false: "/work/tmp/resource.pdf\napplication/pdf  3 bytes\n"} {
		var out bytes.Buffer
		if writeExecutionResult(&out, mode, request.Operation, "", data, err) != nil || out.String() != want {
			t.Fatalf("unexpected download output, json=%t", mode)
		}
	}
}
