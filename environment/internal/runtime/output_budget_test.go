package runtime

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestRuntimeEncodeResultEnforcesBudgetOnTextAndJSON(t *testing.T) {
	r := newEncodingRuntime(t, &testUploader{})

	t.Run("text-exceeds-budget", func(t *testing.T) {
		res := CapabilityResult{
			CallID:   testInvocationID,
			Contents: []ResultContent{{Type: "text", Text: strings.Repeat("x", 2048)}},
		}
		if _, err := r.encodeResult(context.Background(), testInvocationID, res, 1024, false); err == nil || !strings.Contains(err.Error(), "exceeds the tool output size limit") {
			t.Fatalf("encodeResult text over budget err=%v, want limit error", err)
		}
	})

	t.Run("fractional-MiB", func(t *testing.T) {
		const limit = 3 * bytesPerMiB / 2
		res := CapabilityResult{CallID: testInvocationID, Contents: []ResultContent{{Type: "text", Text: strings.Repeat("x", int(limit)+1)}}}
		_, err := r.encodeResult(context.Background(), testInvocationID, res, limit, false)
		if err == nil || !strings.HasPrefix(err.Error(), "Tool output is 1.500001 MiB, which exceeds the tool output size limit of 1.5 MiB.") {
			t.Fatalf("one byte over fractional limit: %v", err)
		}
	})

	t.Run("json-exceeds-budget", func(t *testing.T) {
		payload := json.RawMessage(`"` + strings.Repeat("y", 2048) + `"`)
		res := CapabilityResult{
			CallID:   testInvocationID,
			Contents: []ResultContent{{Type: "json", JSON: payload}},
		}
		if _, err := r.encodeResult(context.Background(), testInvocationID, res, 1024, false); err == nil || !strings.Contains(err.Error(), "exceeds the tool output size limit") {
			t.Fatalf("encodeResult json over budget err=%v, want limit error", err)
		}
	})

	t.Run("error-result-text-exceeds-budget", func(t *testing.T) {
		res := CapabilityResult{
			CallID:   testInvocationID,
			Error:    true,
			Details:  json.RawMessage(`{"code":"INVALID_ARGUMENT"}`),
			Contents: []ResultContent{{Type: "text", Text: strings.Repeat("z", 2048)}},
		}
		if _, err := r.encodeResult(context.Background(), testInvocationID, res, 1024, false); err == nil || !strings.Contains(err.Error(), "exceeds the tool output size limit") {
			t.Fatalf("encodeResult error text over budget err=%v, want limit error", err)
		}
	})
}

func TestRuntimeExecuteEnforcesBudgetOnFailedCodeResult(t *testing.T) {
	c := newTestConnection()
	queueHandshake(c)
	c.push(invocationEnvelope()) // MaxOutputBytes = 1024
	r := newInvocationRuntime(t, c, func(_ context.Context, call CapabilityCall, _ CapabilityContext) (CapabilityResult, error) {
		return CapabilityResult{
			CallID:   call.InvocationID,
			Error:    true,
			Details:  json.RawMessage(`{"code":"FAILED"}`),
			Contents: []ResultContent{{Type: "text", Text: strings.Repeat("e", 4096)}},
		}, nil
	})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()

	frames := c.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_FAILED) == 1
	})
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	for _, frame := range frames {
		if frame.MessageType == protocol.MessageType_FAILED {
			msg := frame.GetFailed().GetMessage()
			if len(msg) > 1024 || !strings.Contains(msg, "exceeds the tool output size limit") {
				t.Fatalf("FAILED frame bypassed output budget: len=%d msg=%q", len(msg), msg[:min(len(msg), 120)])
			}
		}
	}
}
