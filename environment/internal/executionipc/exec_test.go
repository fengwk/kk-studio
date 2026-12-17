package executionipc

import (
	"bytes"
	"context"
	"errors"
	"io"
	"strings"
	"testing"
)

func TestCallExecStreamsOutputAndPreservesExitResult(t *testing.T) {
	registry := new(Registry)
	identity := Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}
	handle, err := registry.Issue(identity, EnvExec)
	if err != nil {
		t.Fatal(err)
	}
	wantStdin := []byte{0, 1, 255}
	server, err := Listen(registry, nil, func(_ context.Context, got Identity, request ExecRequest, stdout, stderr io.Writer) (ExecResult, error) {
		if got != identity || request.Target != "target" || request.Workdir != "/work" || !bytes.Equal(request.Stdin, wantStdin) {
			t.Errorf("exec handler received identity=%+v request=%+v", got, request)
		}
		_, _ = stdout.Write([]byte("out\x00"))
		_, _ = stderr.Write([]byte("err\n"))
		code := uint32(23)
		return ExecResult{OperationID: "operation-1", Status: ExecExited, ExitCode: &code}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()

	var stdout, stderr bytes.Buffer
	result, err := CallExec(context.Background(), server.Addr(), handle, ExecRequest{
		Target: "target", Workdir: "/work", Argv: []string{"command", "arg"}, Stdin: wantStdin,
	}, &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	if stdout.String() != "out\x00" || stderr.String() != "err\n" || result.OperationID != "operation-1" || result.Status != ExecExited || result.ExitCode == nil || *result.ExitCode != 23 {
		t.Fatalf("stdout=%q stderr=%q result=%+v", stdout.String(), stderr.String(), result)
	}
}

func TestCallExecReportsSafeUnknownOutcome(t *testing.T) {
	registry := new(Registry)
	handle, err := registry.Issue(Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}, EnvExec)
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, nil, func(_ context.Context, _ Identity, _ ExecRequest, stdout, _ io.Writer) (ExecResult, error) {
		_, _ = io.WriteString(stdout, "partial")
		return ExecResult{OperationID: "operation-unknown", Status: ExecUnknown}, errors.New("private command error")
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	var stdout bytes.Buffer
	result, err := CallExec(context.Background(), server.Addr(), handle,
		ExecRequest{Target: "target", Workdir: "/work", Argv: []string{"command"}}, &stdout, io.Discard)
	if err == nil || err.Error() != "command outcome is unknown" || result.OperationID != "operation-unknown" || result.Status != ExecUnknown || result.ExitCode != nil || stdout.String() != "partial" {
		t.Fatalf("result=%+v stdout=%q error=%v", result, stdout.String(), err)
	}
	if strings.Contains(err.Error(), "private command error") {
		t.Fatal("handler error leaked into the IPC diagnostic")
	}
}

func TestCallExecRequiresExecGrant(t *testing.T) {
	registry := new(Registry)
	handle, err := registry.Issue(Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}, EnvList)
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, nil, func(context.Context, Identity, ExecRequest, io.Writer, io.Writer) (ExecResult, error) {
		t.Fatal("unauthorized exec handler was called")
		return ExecResult{}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	_, err = CallExec(context.Background(), server.Addr(), handle,
		ExecRequest{Target: "target", Workdir: "/work", Argv: []string{"command"}}, io.Discard, io.Discard)
	if !errors.Is(err, ErrForbidden) {
		t.Fatalf("error=%v, want ErrForbidden", err)
	}
}
