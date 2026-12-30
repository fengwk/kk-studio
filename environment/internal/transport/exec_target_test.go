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
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

// The real native supervisor starts the current executable as its guardian.
func init() {
	if len(os.Args) > 1 && os.Args[1] == "__native-helper" {
		os.Exit(native.HelperMain(os.Args[2:]))
	}
}

// pi-base docs/tools/shell.zh-CN.md: bounded foreground execution;
// KK enforces a 24-hour Daemon hard limit independently of the Server deadline.
func TestExecForegroundMaximum(t *testing.T) {
	if got := NewExecTarget(nil).hardLimit; got != 24*time.Hour {
		t.Fatalf("hard limit = %v, want 24h", got)
	}
}

// pi-base docs/tools/shell.zh-CN.md: exit code and stdout/stderr contract.
// Output is streamed separately, with raw argv and an empty stdin, under the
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
			grant.operationID = nextNumericTestID()
			var stdout, stderr bytes.Buffer
			argument := "a b; exit 90"
			start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{
				"sh", "-c", `test -z "$KK_EXECUTION_HANDLE$KK_IPC_ADDR" || exit 99; printf '%s\n' "$1"; cat; printf err >&2; exit "$2"`,
				"fixture", argument, tc.code,
			}}
			result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, &stdout, &stderr)
			if err != nil || result.GetState() != protocol.ExecOutcome_EXITED || result.GetExitCode() != tc.want {
				t.Fatalf("exec result = %v, %v; want exit %d", result, err, tc.want)
			}
			if stdout.String() != argument+"\n" || stderr.String() != "err" {
				t.Fatalf("stdout %q, stderr %q", stdout.String(), stderr.String())
			}
		})
	}
}

// pi-base docs/tools/shell.zh-CN.md: large output must remain available, not silently truncated.
func TestExecLargeOutputIsLossless(t *testing.T) {
	ctx, target, grant := execFixture(t)
	var output bytes.Buffer
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", "printf '%65536s' ''"}}
	result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, &output, io.Discard)
	if err != nil || result.GetState() != protocol.ExecOutcome_EXITED || result.GetExitCode() != 0 {
		t.Fatalf("exec result = %v, %v", result, err)
	}
	if output.Len() != 65536 || strings.Trim(output.String(), " ") != "" {
		t.Fatalf("output not preserved: %d bytes", output.Len())
	}
}

// pi-base docs/tools/shell.zh-CN.md: timeout requests process-tree termination.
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

// pi-base docs/tools/shell.zh-CN.md: cancellation terminates the running command.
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
	other.executionID = nextNumericTestID()
	result = queryExecReceipt(t, ctx, target, other)
	if result.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("other execution read receipt: %v", result)
	}
}

// An operation may start whenever its stream grant is present; no wall-clock start deadline applies.
func TestExecGrantAdmissionStartsWithoutDeadline(t *testing.T) {
	ctx, target, grant := execFixture(t)
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", "printf x >> marker"}}
	result, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
	if err != nil || result.GetState() != protocol.ExecOutcome_EXITED {
		t.Fatalf("grant-authorized OPEN was not started: %v, %v", result, err)
	}
	if _, err := os.Stat(filepath.Join(grant.workdir, "marker")); err != nil {
		t.Fatalf("grant-authorized OPEN did not run command: %v", err)
	}
}

// Grant presence admits an operation independently of wall-clock timestamps.
func TestExecGrantAdmissionHasNoStartDeadline(t *testing.T) {
	target := NewExecTarget(nil)
	key := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
	admitted, _ := target.reserve(key, time.Unix(1, 0))
	if !admitted {
		t.Fatal("grant-authorized operation was rejected based on wall-clock time")
	}
}

func TestExecHistorySaturationPreservesUnknownAndAdmitsNewOperations(t *testing.T) {
	target := NewExecTarget(nil)
	for range execCapacity {
		key := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
		if got := target.statusOrNotStarted(key, true); got.GetState() != protocol.ExecOutcome_NOT_STARTED {
			t.Fatalf("initial absent receipt = %v", got)
		}
	}
	// Expire receipts to isolate historical-evidence saturation from active capacity.
	target.mu.Lock()
	for key, receipt := range target.receipts {
		receipt.retainUntil = time.Now().Add(-time.Second)
		target.receipts[key] = receipt
	}
	target.mu.Unlock()

	grant := &protocol.ExecStreamGrant{ExecutionId: nextNumericTestID(), ControlId: nextNumericTestID()}
	scope, err := proto.Marshal(grant)
	if err != nil {
		t.Fatal(err)
	}
	key := execKey{grant.GetExecutionId(), grant.GetControlId(), nextNumericTestID()}
	if !target.RecordPeerAdmission(decimalReference(key.operationID), scope) {
		t.Fatal("new operation admission refused after history saturation")
	}
	if admitted, _ := target.reserve(key, time.Now()); !admitted {
		t.Fatal("new operation could not reserve after history saturation")
	}
	result := &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}
	target.record(key, result)
	if admitted, existing := target.reserve(key, time.Now()); admitted || existing.GetState() != protocol.ExecOutcome_EXITED {
		t.Fatalf("recent duplicate = %v, %v; want existing terminal receipt", admitted, existing)
	}
	missing := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
	if got := target.statusOrNotStarted(missing, true); got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("absence after history saturation = %v; want UNKNOWN", got)
	}
}

func TestExecDuplicateOperationReturnsExistingReceipt(t *testing.T) {
	target := NewExecTarget(nil)
	key := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
	if admitted, _ := target.reserve(key, time.Now()); !admitted {
		t.Fatal("initial admission rejected")
	}
	result := &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}
	target.record(key, result)
	if target.record(key, &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}) {
		t.Fatal("terminal receipt accepted a second terminal write")
	}
	if admitted, reused := target.reserve(key, time.Now()); admitted || reused.GetState() != protocol.ExecOutcome_EXITED {
		t.Fatalf("duplicate operation replay = %v, %v; want original EXITED receipt", admitted, reused)
	}
	if got := target.status(key); got.GetState() != protocol.ExecOutcome_EXITED {
		t.Fatalf("duplicate operation changed stored result: %v", got)
	}
}

// Capacity is reached through ordinary reservations; a late OPEN then remains UNKNOWN.
func TestExecFullCapacityDoesNotForgeNotStarted(t *testing.T) {
	ctx, target, grant := execFixture(t)
	now := time.Now()
	for range execCapacity {
		key := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
		if admitted, _ := target.reserve(key, now); !admitted {
			t.Fatal("normal admission failed before receipt capacity was reached")
		}
	}
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"true"}}
	if _, err := StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard); err == nil {
		t.Fatal("full-capacity grant OPEN was accepted")
	}
	if got := queryExecReceipt(t, ctx, target, grant).GetState(); got != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("full-capacity miss = %s, want UNKNOWN", got)
	}
}

func TestExecRejectsOpenSelfReportedScope(t *testing.T) {
	ctx, target, grant := execFixture(t)
	open := &protocol.ExecOpen{Request: &protocol.ExecOpen_Start{
		Start: &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"true"}},
	}}
	params, err := proto.Marshal(open)
	if err != nil {
		t.Fatal(err)
	}
	params = protowire.AppendTag(params, 4, protowire.VarintType)
	params = protowire.AppendVarint(params, uint64(grant.executionID))
	params, err = proto.Marshal(&protocol.EndToEndOpen{Reference: decimalReference(grant.operationID), Params: params})
	if err != nil {
		t.Fatal(err)
	}
	stream, err := execTestSession(t, ctx, target, grant).OpenStream(ctx, execStreamType, params, execPriority)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := stream.WaitOpen(ctx); err == nil || errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("unauthorized OPEN was not refused: %v", err)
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

type execGrant struct {
	executionID, controlID, operationID int64
	workdir                             string
}

func execGrantMessage(grant execGrant) *protocol.ExecStreamGrant {
	return &protocol.ExecStreamGrant{ExecutionId: grant.executionID, ControlId: grant.controlID, Workdir: grant.workdir}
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
	entries := []*protocol.CapabilityDescriptor{{Name: "exec", Version: 1}}
	c, studio, control := managedPeer(t, ctx, DialConfig{Register: func(c *ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries, capability.Registration{
			Name: "exec", Version: 1,
			Messages: []protocol.MessageType{protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY},
			Receipts: []protocol.EnvOperationKey_Kind{protocol.EnvOperationKey_EXEC},
			PeerStreams: map[string]capability.PeerStream{
				"exec": {Serve: target.ServePeer, Admit: target.RecordPeerAdmission},
			},
			Receive: map[protocol.MessageType]capability.MessageHandler{
				protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY: c.OperationReceiptHandler(target, nil),
			},
		})
	}})
	defer c.Close()
	if err := c.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	readTestEnvelope(t, control)
	peer := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, peer, []string{"exec"}, false)
	environment := productionEnvironmentID
	key := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, OperationId: grant.operationID,
		SourceExecutionId: grant.executionID, ControlId: grant.controlID}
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
	grant := execGrant{executionID: nextNumericTestID(), controlID: nextNumericTestID(), operationID: nextNumericTestID(), workdir: t.TempDir()}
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
				endToEndOpen := new(protocol.EndToEndOpen)
				if err = proto.Unmarshal(stream.Params(), endToEndOpen); err == nil {
					err = func() error {
						target.serveWithReserveHook(ctx, stream, endToEndOpen.Reference, endToEndOpen.Params, execGrantMessage(grant), nil)
						// Keep the carrier alive until the client can read the completed reply.
						<-server.Done()
						return nil
					}()
				}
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
	params, err := proto.Marshal(&protocol.ExecOpen{
		Request: &protocol.ExecOpen_Start{Start: &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", script}}},
	})
	if err != nil {
		t.Fatal(err)
	}
	params, err = proto.Marshal(&protocol.EndToEndOpen{Reference: decimalReference(grant.operationID), Params: params})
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

func TestExecAdmissionReclaimsSlotsOnEarlyRejectAndCancel(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	client, server := p2pTestMuxPair(t, ctx)
	defer client.Close()
	defer server.Close()

	target := NewExecTarget(nil)
	workdir := t.TempDir()
	otherDir := t.TempDir()
	validParams, err := proto.Marshal(&protocol.ExecOpen{
		Request: &protocol.ExecOpen_Start{Start: &protocol.ExecStart{Workdir: workdir, Argv: []string{"true"}}},
	})
	if err != nil {
		t.Fatal(err)
	}
	badWorkdirParams, err := proto.Marshal(&protocol.ExecOpen{
		Request: &protocol.ExecOpen_Start{Start: &protocol.ExecStart{Workdir: otherDir, Argv: []string{"true"}}},
	})
	if err != nil {
		t.Fatal(err)
	}

	// Exhaust well past execCapacity (4096) with early rejections and pre-canceled streams.
	for i := range execCapacity + 32 {
		grant := &protocol.ExecStreamGrant{ExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(), Workdir: workdir}
		scope, err := proto.Marshal(grant)
		if err != nil {
			t.Fatal(err)
		}
		opID := nextNumericTestID()
		if !target.RecordPeerAdmission(decimalReference(opID), scope) {
			t.Fatalf("RecordPeerAdmission refused at iteration %d (leaked admitted slots=%d)", i, len(target.admitted))
		}
		var (
			streamType = execStreamType
			priority   = uint8(execPriority)
			params     = badWorkdirParams
			serveCtx   = ctx
		)
		switch i % 4 {
		case 0:
			params = badWorkdirParams // workdir mismatch
		case 1:
			params = []byte{0xff, 0xff, 0xff} // invalid ExecOpen protobuf
		case 2:
			streamType = "wrong-type" // wrong stream type
		case 3:
			params = validParams
			canceled, stop := context.WithCancel(ctx)
			stop()
			serveCtx = canceled // pre-canceled stream before reserve
		}
		out, err := client.OpenStream(ctx, streamType, nil, priority)
		if err != nil {
			t.Fatalf("OpenStream %d: %v", i, err)
		}
		in, err := server.AcceptStream(ctx)
		if err != nil {
			t.Fatalf("AcceptStream %d: %v", i, err)
		}
		target.ServePeer(serveCtx, in, decimalReference(opID), 0, params, scope)
		_, _ = out.WaitOpen(ctx)
		_ = out.Close()
	}

	target.mu.Lock()
	leaked := len(target.admitted)
	target.mu.Unlock()
	if leaked != 0 {
		t.Fatalf("leaked exec admitted slots = %d; want 0", leaked)
	}

	// Fresh operation must still be admitted and reserved after > execCapacity early rejections.
	freshGrant := &protocol.ExecStreamGrant{ExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(), Workdir: workdir}
	freshScope, err := proto.Marshal(freshGrant)
	if err != nil {
		t.Fatal(err)
	}
	freshKey := execKey{freshGrant.ExecutionId, freshGrant.ControlId, nextNumericTestID()}
	if !target.RecordPeerAdmission(decimalReference(freshKey.operationID), freshScope) {
		t.Fatal("fresh operation refused after early rejections")
	}
	if admitted, _ := target.reserve(freshKey, time.Now()); !admitted {
		t.Fatal("fresh operation could not reserve after early rejections")
	}
	if !target.record(freshKey, &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}) {
		t.Fatal("failed to record fresh operation outcome")
	}
	// Duplicate key replay must still return existing receipt and never re-run.
	if admitted, existing := target.reserve(freshKey, time.Now()); admitted || existing.GetState() != protocol.ExecOutcome_EXITED {
		t.Fatalf("duplicate reserve = %v, %v; want false, EXITED", admitted, existing)
	}
	// History must not have been polluted into incomplete state by early rejections.
	unseenKey := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
	if got := target.statusOrNotStarted(unseenKey, true); got.GetState() != protocol.ExecOutcome_NOT_STARTED {
		t.Fatalf("unseen settle after early rejections = %v; want NOT_STARTED", got)
	}

	// Concurrent same-key admission: Stream A early-rejects must NOT delete Stream B's pending admission.
	sharedGrant := &protocol.ExecStreamGrant{ExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(), Workdir: workdir}
	sharedScope, err := proto.Marshal(sharedGrant)
	if err != nil {
		t.Fatal(err)
	}
	sharedKey := execKey{sharedGrant.ExecutionId, sharedGrant.ControlId, nextNumericTestID()}
	if !target.RecordPeerAdmission(decimalReference(sharedKey.operationID), sharedScope) {
		t.Fatal("stream A admission refused")
	}
	if !target.RecordPeerAdmission(decimalReference(sharedKey.operationID), sharedScope) {
		t.Fatal("stream B admission refused")
	}
	// Pre-handler query while admitted must remain UNKNOWN even with settle=true.
	if got := target.statusOrNotStarted(sharedKey, true); got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("pre-handler settle = %v; want UNKNOWN", got)
	}
	outA, err := client.OpenStream(ctx, execStreamType, nil, execPriority)
	if err != nil {
		t.Fatal(err)
	}
	inA, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	target.ServePeer(ctx, inA, decimalReference(sharedKey.operationID), 0, badWorkdirParams, sharedScope)
	_, _ = outA.WaitOpen(ctx)
	_ = outA.Close()

	// Stream B's admission must still be present (pre-handler still UNKNOWN) and consumable by reserve!
	if got := target.statusOrNotStarted(sharedKey, true); got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("stream B pre-handler settle after stream A reject = %v; want UNKNOWN", got)
	}
	if admitted, _ := target.reserve(sharedKey, time.Now()); !admitted {
		t.Fatal("stream B could not reserve after stream A early reject")
	}

	// Reverse order: Stream C arrives for same key AFTER reserve, fails early, must NOT touch receipt.
	if !target.RecordPeerAdmission(decimalReference(sharedKey.operationID), sharedScope) {
		t.Fatal("stream C admission for active key refused")
	}
	outC, err := client.OpenStream(ctx, execStreamType, nil, execPriority)
	if err != nil {
		t.Fatal(err)
	}
	inC, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	target.ServePeer(ctx, inC, decimalReference(sharedKey.operationID), 0, badWorkdirParams, sharedScope)
	_, _ = outC.WaitOpen(ctx)
	_ = outC.Close()
	if got := target.status(sharedKey); got.GetState() != protocol.ExecOutcome_RUNNING {
		t.Fatalf("active receipt altered by late rejected stream: %v", got)
	}
}
