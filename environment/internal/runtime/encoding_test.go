package runtime

import (
	"context"
	"encoding/json"
	"errors"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
)

type testUploader struct{ calls int }

func (u *testUploader) Upload(_ context.Context, _ string, content ResultContent) (ResultContent, error) {
	u.calls++
	return ResultContent{Type: "resource", UploadID: 9007199254740993, MediaType: content.MediaType, Name: content.Name, Size: int64(len(content.Bytes)), SHA256: "abc"}, nil
}

func managedRuntimeEnvironmentConfigForTest(t *testing.T, environmentID int64) *EnvironmentConfigRuntime {
	t.Helper()
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: freshRuntimeConfigForTest(t, environmentID),
		Prepare: func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (PreparedConfiguration, error) {
			return &testPreparedConfiguration{config: candidate}, nil
		},
		Status: NewStatusTracker(),
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(manager.Close)
	return manager
}

func newEncodingRuntime(t *testing.T, uploader ResourceUploader) *Runtime {
	t.Helper()
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: testEnvironmentID, Connections: fixedConnectionFactory{connection: newTestConnection()}, Resources: uploader, EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID)})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

// Externalizes binary output and emits the returned resource reference.
func TestRuntimeEncodesUploadedBinaryResult(t *testing.T) {
	uploader := &testUploader{}
	r := newEncodingRuntime(t, uploader)
	got, err := r.encodeResult(context.Background(), testInvocationID, CapabilityResult{CallID: testInvocationID, Contents: []ResultContent{{Type: "binary", Bytes: []byte("abc"), MediaType: "text/plain"}}}, 8, false)
	if err != nil {
		t.Fatal(err)
	}
	if uploader.calls != 1 || len(got.Contents) != 1 || got.Contents[0].GetResource().GetUploadId() != 9007199254740993 {
		t.Fatalf("unexpected upload result: calls=%d result=%+v", uploader.calls, got)
	}
}

// Checks the full aggregate before performing any binary upload.
func TestRuntimeRejectsResultOverResourceBudgetBeforeUpload(t *testing.T) {
	uploader := &testUploader{}
	r := newEncodingRuntime(t, uploader)
	_, err := r.encodeResult(context.Background(), testInvocationID, CapabilityResult{CallID: testInvocationID, Contents: []ResultContent{{Type: "resource", Size: 2}, {Type: "binary", Bytes: []byte("ab")}}}, 3, false)
	want := "Tool output is 0.000004 MiB, which exceeds the tool output size limit of 0.0000029 MiB. The tool ran but its output was discarded; side effects may have occurred. Request a smaller result, for example a narrower read range or filtered command output, or ask the user to raise the limit in system settings."
	if err == nil || err.Error() != want {
		t.Fatalf("unexpected budget error: %v", err)
	}
	if uploader.calls != 0 {
		t.Fatalf("uploaded before aggregate validation: calls=%d", uploader.calls)
	}
}

// Replaces blank errors with the caller's fixed safe fallback.
func TestSafeErrorMessageUsesFallbackForBlankMessages(t *testing.T) {
	if got := safeErrorMessage(errors.New("  \t"), "capability execution failed"); got != "capability execution failed" {
		t.Fatalf("blank error fallback = %q", got)
	}
	if got := safeErrorMessage(nil, "managed update failed"); got != "managed update failed" {
		t.Fatalf("nil error fallback = %q", got)
	}
	if got := safeErrorMessage(errors.New("specific failure"), "capability execution failed"); got != "specific failure" {
		t.Fatalf("specific error message = %q", got)
	}
}

// Permits text and JSON progress but rejects binary content without uploading it.
func TestRuntimeEncodesProgressAndRejectsBinaryProgress(t *testing.T) {
	uploader := &testUploader{}
	r := newEncodingRuntime(t, uploader)
	got, err := r.encodeResult(context.Background(), testInvocationID, CapabilityResult{CallID: testInvocationID, Details: json.RawMessage(`{}`), Contents: []ResultContent{{Type: "text", Text: "partial"}, {Type: "json", JSON: json.RawMessage(`{"ok":true}`)}}}, 0, true)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Contents) != 2 || got.Contents[0].GetText().GetText() != "partial" || got.Contents[1].GetJson().GetJson() != `{"ok":true}` {
		t.Fatalf("unexpected progress encoding: %+v", got)
	}
	_, err = r.encodeResult(context.Background(), testInvocationID, CapabilityResult{CallID: testInvocationID, Contents: []ResultContent{{Type: "binary", Bytes: []byte("x")}}}, 0, true)
	if err == nil || err.Error() != "progress does not allow binary content" {
		t.Fatalf("unexpected binary progress error: %v", err)
	}
	if uploader.calls != 0 {
		t.Fatalf("progress unexpectedly uploaded binary: calls=%d", uploader.calls)
	}
}
