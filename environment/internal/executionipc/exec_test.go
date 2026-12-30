package executionipc

import (
	"bytes"
	"context"
	"errors"
	"io"
	"slices"
	"strings"
	"testing"
)

func TestCallExecStreamsOutputAndPreservesExitResult(t *testing.T) {
	registry := new(Registry)
	identity := Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)}
	handle, _, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, nil, func(_ context.Context, got Identity, request ExecRequest, stdout, stderr io.Writer) (ExecResult, error) {
		if got != identity || request.Target != "9223372036854775807" || request.Workdir != "/work" || !slices.Equal(request.Argv, []string{"command", "arg"}) {
			t.Errorf("exec handler received identity=%+v request=%+v", got, request)
		}
		_, _ = stdout.Write([]byte("out\x00"))
		_, _ = stderr.Write([]byte("err\n"))
		code := uint32(23)
		return ExecResult{OperationID: "9007199254740993", Status: ExecExited, ExitCode: &code}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()

	var stdout, stderr bytes.Buffer
	result, err := CallExec(context.Background(), server.Addr(), handle, ExecRequest{
		Target: "9223372036854775807", Workdir: "/work", Argv: []string{"command", "arg"},
	}, &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	if stdout.String() != "out\x00" || stderr.String() != "err\n" || result.OperationID != "9007199254740993" || result.Status != ExecExited || result.ExitCode == nil || *result.ExitCode != 23 {
		t.Fatalf("stdout=%q stderr=%q result=%+v", stdout.String(), stderr.String(), result)
	}
}

func TestCallExecReportsSafeUnknownOutcome(t *testing.T) {
	registry := new(Registry)
	handle, _, err := registry.Issue(t.Context(), Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, nil, func(_ context.Context, _ Identity, _ ExecRequest, stdout, _ io.Writer) (ExecResult, error) {
		_, _ = io.WriteString(stdout, "partial")
		return ExecResult{OperationID: "9007199254740994", Status: ExecUnknown}, errors.New("private command error")
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	var stdout bytes.Buffer
	result, err := CallExec(context.Background(), server.Addr(), handle,
		ExecRequest{Target: "9223372036854775807", Workdir: "/work", Argv: []string{"command"}}, &stdout, io.Discard)
	if err == nil || err.Error() != "command outcome is unknown" || result.OperationID != "9007199254740994" || result.Status != ExecUnknown || result.ExitCode != nil || stdout.String() != "partial" {
		t.Fatalf("result=%+v stdout=%q error=%v", result, stdout.String(), err)
	}
	if strings.Contains(err.Error(), "private command error") {
		t.Fatal("handler error leaked into the IPC diagnostic")
	}
}
