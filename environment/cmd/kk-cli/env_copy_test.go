package main

import (
	"context"
	"encoding/json"
	"errors"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
)

func TestDaemonCopyPreservesUnavailablePeerFailure(t *testing.T) {
	const (
		localID  = "33333333-3333-4333-8333-333333333333"
		targetID = "44444444-4444-4444-8444-444444444444"
	)
	runtime := &unavailableCopyRuntime{target: json.RawMessage(`{"write":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`)}
	result, err := runDaemonCopy(context.Background(), runtime, executionipc.Identity{ExecutionID: "execution", ControlID: "turn"}, localID,
		copyRequest{from: localID, to: targetID, src: "/source", dst: "/destination"})
	if !errors.Is(err, executionipc.ErrUnavailable) {
		t.Fatalf("copy result = %s, error = %v; want ErrUnavailable", result, err)
	}
	if len(runtime.requests) != 2 || runtime.requests[0].Args[0] != "start" || runtime.requests[1].Args[0] != "not-started" {
		t.Fatalf("copy execution requests = %#v; want start then not-started evidence", runtime.requests)
	}
}

type unavailableCopyRuntime struct {
	target   json.RawMessage
	requests []executionipc.Request
}

func (r *unavailableCopyRuntime) ForwardExecution(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
	r.requests = append(r.requests, request)
	if request.Args[0] == "start" {
		return r.target, nil
	}
	return json.RawMessage(`{}`), nil
}

func (*unavailableCopyRuntime) ReadyConnection() daemonruntime.Connection { return nil }
