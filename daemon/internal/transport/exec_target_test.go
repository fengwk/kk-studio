//go:build linux || darwin

package transport

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

// The real native supervisor starts the current executable as its guardian.
func init() {
	if len(os.Args) > 1 && os.Args[1] == "__native-helper" {
		os.Exit(native.HelperMain(os.Args[2:]))
	}
}

// Output is streamed separately, with raw argv and bounded stdin, under the
// operating system supervisor. Neither inherited IPC credential is delegated.
func TestExecManagedOutput(t *testing.T) {
	t.Setenv(executionipc.HandleEnv, "parent-handle")
	t.Setenv(executionipc.AddressEnv, "parent-address")
	ctx, target, grant := execFixture(t)
	for _, tc := range []struct {
		name, code string
		want       uint32
	}{
		{"success", "0", 0}, {"nonzero", "19", 19},
	} {
		t.Run(tc.name, func(t *testing.T) {
			grant.operationID = uuid.New()
			var stdout, stderr bytes.Buffer
			argument := "a b; exit 90"
			start := &protocol.ExecStart{Workdir: grant.workdir, Stdin: []byte("data\n"), Argv: []string{
				"sh", "-c", `test -z "$KK_EXECUTION_HANDLE$KK_IPC_ADDR" || exit 99; printf '%s\n' "$1"; cat; printf err >&2; exit "$2"`,
				"fixture", argument, tc.code,
			}}
			result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, &stdout, &stderr)
			if err != nil || result.GetState() != protocol.ExecOutcome_EXITED || result.GetExitCode() != tc.want {
				t.Fatalf("exec result = %v, %v; want exit %d", result, err, tc.want)
			}
			if stdout.String() != argument+"\ndata\n" || stderr.String() != "err" {
				t.Fatalf("stdout %q, stderr %q", stdout.String(), stderr.String())
			}
		})
	}
}

// The scope is shut down with a proof even if no usable exit code is available.
func TestExecLeaseAndHardDeadline(t *testing.T) {
	t.Run("no renewal", func(t *testing.T) {
		ctx, target, grant := execFixture(t)
		target.lease = 750 * time.Millisecond
		stream := openExecFixture(t, ctx, execTestSession(t, ctx, target, grant), grant, `printf ready; exec sleep 60`)
		p, err := readExecPacket(stream)
		if err != nil || string(p.GetStdout()) != "ready" {
			t.Fatalf("start output = %v, %v", p, err)
		}
		p, err = readExecPacket(stream)
		assertTerminated(t, p.GetOutcome(), err)
		_ = stream.CloseWrite()
	})
	t.Run("hard deadline with healthy source", func(t *testing.T) {
		ctx, target, grant := execFixture(t)
		target.lease = 5 * time.Second
		target.hardLimit = 3 * time.Second // the normal source sends its first heartbeat at 2s
		start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sleep", "60"}}
		result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
		assertTerminated(t, result, err)
	})
}

// Losing the data carrier ends a still-running scope. Studio's independent
// control connection can obtain the resulting proof without a relay ticket.
func TestExecCutEndsRunningScope(t *testing.T) {
	ctx, target, grant := execFixture(t)
	src := execTestSession(t, ctx, target, grant)
	stream := openExecFixture(t, ctx, src, grant, `printf ready; exec sleep 60`)
	p, err := readExecPacket(stream)
	if err != nil || string(p.GetStdout()) != "ready" {
		t.Fatalf("start output = %v, %v", p, err)
	}
	if err := src.Close(); err != nil {
		t.Fatal(err)
	}
	waitExecReceipt(t, ctx, target, grant)
	result := queryExecReceipt(t, ctx, target, grant)
	assertTerminated(t, result, nil)
}

// Lose the carrier with the terminal packet unread, then recover only the control receipt.
func TestExecControlReceiptAfterCutDoesNotReplay(t *testing.T) {
	ctx, target, grant := execFixture(t)
	src := execTestSession(t, ctx, target, grant)
	stream := openExecFixture(t, ctx, src, grant, `printf x >> marker; printf ready; while [ ! -f done ]; do sleep 0.05; done; exit 23`)
	p, err := readExecPacket(stream)
	if err != nil || string(p.GetStdout()) != "ready" {
		t.Fatalf("start output = %v, %v", p, err)
	}
	result := queryExecReceipt(t, ctx, target, grant)
	if result.GetState() != protocol.ExecOutcome_RUNNING {
		t.Fatalf("control receipt before release = %v", result)
	}
	if err := os.WriteFile(filepath.Join(grant.workdir, "done"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	// Wait for exit evidence to exist, without consuming the terminal stream DATA.
	waitExecReceipt(t, ctx, target, grant)
	_ = src.Close()
	result = queryExecReceipt(t, ctx, target, grant)
	if result.GetState() != protocol.ExecOutcome_EXITED || result.GetExitCode() != 23 {
		t.Fatalf("control receipt after cut = %v", result)
	}
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", "printf x >> marker"}}
	replay, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
	if err != nil || replay.GetState() != protocol.ExecOutcome_EXITED || replay.GetExitCode() != 23 {
		t.Fatalf("replayed start result = %v, %v; want original exit receipt", replay, err)
	}
	marker, err := os.ReadFile(filepath.Join(grant.workdir, "marker"))
	if err != nil || string(marker) != "x" {
		t.Fatalf("marker = %q, %v", marker, err)
	}
	other := grant
	other.executionID = uuid.New()
	result = queryExecReceipt(t, ctx, target, other)
	if result.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("other execution read receipt: %v", result)
	}
}

// OPEN cannot grant itself a different operation or claim an execution scope.
// A late authenticated OPEN seals its key once, and a replay returns that result without starting a process.
func TestExecExpiredOpenReceiptIsImmutable(t *testing.T) {
	ctx, target, grant := execFixture(t)
	grant.startBefore = time.Now().Add(-11 * time.Second)
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", "printf x >> marker"}}
	result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
	assertExecState(t, result, err, protocol.ExecOutcome_NOT_STARTED)
	assertExecState(t, queryExecReceipt(t, ctx, target, grant), nil, protocol.ExecOutcome_NOT_STARTED)
	result, err = StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
	assertExecState(t, result, err, protocol.ExecOutcome_NOT_STARTED)
	if _, err := os.Stat(filepath.Join(grant.workdir, "marker")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expired OPEN ran command: %v", err)
	}
}

// Window edges are half-open and an expired miss can only be sealed during its fixed evidence tail.
func TestExecAdmissionWindowBoundaries(t *testing.T) {
	target := NewExecTarget(nil)
	startBefore := time.Unix(1_700_000_000, 0)
	lower, deadline := execAdmissionWindow(startBefore)
	for _, tc := range []struct {
		name string
		now  time.Time
		want bool
	}{
		{"lower inclusive", lower, true},
		{"deadline excluded but sealed", deadline, false},
		{"tail end excluded", deadline.Add(targetEvidenceTail), false},
		{"too early", lower.Add(-time.Nanosecond), false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			key := execKey{uuid.New(), uuid.New(), uuid.New()}
			admitted, _ := target.reserve(key, startBefore, tc.now)
			if admitted != tc.want {
				t.Fatalf("admitted = %v, want %v", admitted, tc.want)
			}
		})
	}
}

func TestExecDuplicateGrantMismatchIsUnknown(t *testing.T) {
	target := NewExecTarget(nil)
	key := execKey{uuid.New(), uuid.New(), uuid.New()}
	startBefore := time.Now()
	if admitted, _ := target.reserve(key, startBefore, startBefore); !admitted {
		t.Fatal("initial admission rejected")
	}
	result := &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}
	target.record(key, result)
	if target.record(key, &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}) {
		t.Fatal("terminal receipt accepted a second terminal write")
	}
	if admitted, reused := target.reserve(key, startBefore.Add(time.Second), startBefore); admitted || reused != nil {
		t.Fatalf("mismatched grant returned %v, %v; want UNKNOWN", admitted, reused)
	}
	if got := target.status(key); got.GetState() != protocol.ExecOutcome_EXITED {
		t.Fatalf("mismatched grant changed stored result: %v", got)
	}
}

// Capacity is reached through ordinary reservations; a late OPEN then remains UNKNOWN.
func TestExecFullCapacityDoesNotForgeNotStarted(t *testing.T) {
	ctx, target, grant := execFixture(t)
	now := time.Now()
	validStartBefore := now.Add(20 * time.Second)
	for range execCapacity {
		key := execKey{uuid.New(), uuid.New(), uuid.New()}
		if admitted, _ := target.reserve(key, validStartBefore, now); !admitted {
			t.Fatal("normal admission failed before receipt capacity was reached")
		}
	}
	grant.startBefore = now.Add(-11 * time.Second)
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"true"}}
	if _, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard); err == nil {
		t.Fatal("full-capacity expired OPEN was accepted")
	}
	if got := queryExecReceipt(t, ctx, target, grant).GetState(); got != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("full-capacity miss = %s, want UNKNOWN", got)
	}
}

func TestExecRejectsOpenSelfReportedScope(t *testing.T) {
	ctx, target, grant := execFixture(t)
	for _, addScope := range []bool{false, true} {
		operation := uuid.New()
		if addScope {
			operation = grant.operationID
		}
		open := &protocol.ExecOpen{OperationId: operation, Request: &protocol.ExecOpen_Start{
			Start: &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"true"}},
		}}
		params, err := proto.Marshal(open)
		if err != nil {
			t.Fatal(err)
		}
		if addScope {
			params = protowire.AppendTag(params, 4, protowire.BytesType)
			params = protowire.AppendString(params, grant.executionID)
		}
		stream, err := execTestSession(t, ctx, target, grant).OpenStream(ctx, execStreamType, params, execPriority)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := stream.WaitOpen(ctx); err == nil || errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("unauthorized OPEN was not refused: %v", err)
		}
	}
}

// Start failures after ExecTarget crosses the native start boundary must not be mistaken for exit evidence.
func TestExecStartFailureControlReceipt(t *testing.T) {
	t.Run("real supervisor controlled rejection proves termination", func(t *testing.T) {
		ctx, target, grant := execFixture(t)
		processes, ok := target.processes.(native.UpdateSupervisor)
		if !ok {
			t.Fatal("native supervisor does not support controlled admission rejection")
		}
		if err := processes.Suspend(ctx); err != nil {
			t.Fatal(err)
		}
		start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"true"}}
		result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
		assertExecState(t, result, err, protocol.ExecOutcome_TERMINATED)
		assertExecState(t, queryExecReceipt(t, ctx, target, grant), nil, protocol.ExecOutcome_TERMINATED)
	})

	t.Run("nonconvergence remains unknown", func(t *testing.T) {
		ctx, target, grant := execFixture(t)
		target = NewExecTarget(execStartFailureSupervisor{
			Supervisor: target.processes,
			err:        &native.ProcessScopeNotConvergedError{Cause: errors.New("injected convergence failure")},
		})
		start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"true"}}
		result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
		assertExecState(t, result, err, protocol.ExecOutcome_UNKNOWN)
		assertExecState(t, queryExecReceipt(t, ctx, target, grant), nil, protocol.ExecOutcome_UNKNOWN)
	})
}

type execStartFailureSupervisor struct {
	native.Supervisor
	err error
}

func (s execStartFailureSupervisor) Start(context.Context, native.ProcessSpec) (native.ManagedProcess, error) {
	return nil, s.err
}

func assertExecState(t *testing.T, result *protocol.ExecOutcome, err error, want protocol.ExecOutcome_State) {
	t.Helper()
	if err != nil || result.GetState() != want || result.ExitCode != nil {
		t.Fatalf("exec state = %v, %v; want %s without exit code", result, err, want)
	}
}

func queryExecReceipt(t *testing.T, ctx context.Context, target *ExecTarget, grant execGrant) *protocol.ExecOutcome {
	t.Helper()
	left, right := net.Pipe()
	daemon, studio := relayTestOuter(t, ctx, left, right)
	defer daemon.Close()
	defer studio.Close()
	control, err := daemon.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	peer, err := studio.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := peer.Accept(nil); err != nil {
		t.Fatal(err)
	}
	environment := uuid.New()
	c := &ControlConnection{control: control, session: daemon, ready: make(chan struct{}), environmentID: environment, exec: target}
	const version = "1.3.6"
	if err := c.Send(ctx, &protocol.Envelope{
		MessageType: protocol.MessageType_READY, EnvironmentId: &environment,
		Payload: &protocol.Envelope_Ready{Ready: &protocol.Ready{
			DaemonVersion: proto.String(version), HostInfo: &protocol.HostInfo{
				OperatingSystem: protocol.OperatingSystem_LINUX, Architecture: protocol.Architecture_AMD64,
				TimeZone: proto.String("UTC"), UserName: proto.String("fixture"),
				HomeDirectory: proto.String("/var/empty"), TempDirectory: proto.String("/tmp"),
			}, RuntimeStatus: &protocol.RuntimeSnapshot{Revision: proto.Int64(1), Status: &protocol.RuntimeBody{
				DaemonVersion: proto.String(version), Configuration: &protocol.ConfigurationStatus{AppliedVersion: proto.Int64(1)},
			}},
		}},
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := protocol.ReadFrame(peer); err != nil {
		t.Fatal(err)
	}
	go func() { _, _ = c.Receive(ctx) }()
	key := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, OperationId: grant.operationID,
		SourceExecutionId: grant.executionID, TurnId: grant.turnID}
	request := &protocol.EnvOperationReceiptQuery{RequestId: uuid.New(), Operations: []*protocol.EnvOperationKey{key}}
	encoded, err := protocol.MarshalEnvelope(&protocol.Envelope{MessageType: protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY,
		EnvironmentId: &environment, Payload: &protocol.Envelope_EnvOperationReceiptQuery{EnvOperationReceiptQuery: request}})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(peer, encoded); err != nil {
		t.Fatal(err)
	}
	stop := context.AfterFunc(ctx, func() { _ = studio.Close() })
	defer stop()
	encoded, err = protocol.ReadFrame(peer)
	if err != nil {
		t.Fatal(err)
	}
	envelope, err := protocol.UnmarshalEnvelope(encoded)
	if err != nil {
		t.Fatal(err)
	}
	result := envelope.GetEnvOperationReceiptResult()
	if result.GetRequestId() != request.RequestId || len(result.GetReceipts()) != 1 || !proto.Equal(result.Receipts[0].GetOperation(), key) {
		t.Fatalf("unexpected control receipt: %v", result)
	}
	return result.Receipts[0].GetExec()
}

func waitExecReceipt(t *testing.T, ctx context.Context, target *ExecTarget, grant execGrant) {
	t.Helper()
	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	for queryExecReceipt(t, ctx, target, grant).GetState() == protocol.ExecOutcome_RUNNING {
		select {
		case <-ctx.Done():
			t.Fatal("no exit receipt")
		case <-ticker.C:
		}
	}
}

func assertTerminated(t *testing.T, result *protocol.ExecOutcome, err error) {
	t.Helper()
	if err != nil || result.GetState() != protocol.ExecOutcome_TERMINATED || result.ExitCode != nil {
		t.Fatalf("termination = %v, %v; want proven scope exit with unknown code", result, err)
	}
}

func execFixture(t *testing.T) (context.Context, *ExecTarget, execGrant) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	t.Cleanup(cancel)
	processes, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		cleanup, stop := context.WithTimeout(context.Background(), execCleanupLimit)
		defer stop()
		if err := processes.Close(cleanup); err != nil {
			t.Error(err)
		}
	})
	grant := execGrant{executionID: uuid.New(), turnID: uuid.New(), operationID: uuid.New(), workdir: t.TempDir(), startBefore: time.Now().Add(15 * time.Second)}
	return ctx, NewExecTarget(processes), grant
}

func execTestSession(t *testing.T, ctx context.Context, target *ExecTarget, grant execGrant) *mux.Session {
	t.Helper()
	a, b := net.Pipe()
	done := make(chan error, 1)
	go func() {
		defer b.Close()
		server, err := mux.Accept(ctx, b, mux.Config{})
		if err == nil {
			defer server.Close()
			var stream *mux.Stream
			stream, err = server.AcceptStream(ctx)
			if err == nil {
				target.serve(ctx, stream, grant)
				// Keep the carrier alive until the client can read the completed reply.
				<-server.Done()
			}
		}
		done <- err
	}()
	t.Cleanup(func() {
		_ = a.Close()
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(execCleanupLimit):
			t.Error("exec target did not stop")
		}
	})
	client, err := mux.Dial(ctx, a, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	return client
}

func openExecFixture(t *testing.T, ctx context.Context, session *mux.Session, grant execGrant, script string) *mux.Stream {
	t.Helper()
	params, err := proto.Marshal(&protocol.ExecOpen{OperationId: grant.operationID,
		Request: &protocol.ExecOpen_Start{Start: &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", script}}},
	})
	if err != nil {
		t.Fatal(err)
	}
	stream, err := session.OpenStream(ctx, execStreamType, params, execPriority)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := stream.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	return stream
}
