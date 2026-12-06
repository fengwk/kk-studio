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
			if err != nil || result.GetState() != protocol.ExecOutcome_EXITED || !result.GetExitConfirmed() || result.GetExitCode() != tc.want {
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

// Losing the carrier also ends a still-running scope; a fresh authorized
// status stream cannot renew it and does not invent an exit code.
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
	grant.statusOnly, grant.startBefore = true, time.Time{}
	result, err := QueryExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID)
	assertTerminated(t, result, err)
}

// Lose the carrier with the terminal packet unread, then recover only the receipt.
func TestExecQueryAfterCutDoesNotReplay(t *testing.T) {
	ctx, target, grant := execFixture(t)
	src := execTestSession(t, ctx, target, grant)
	stream := openExecFixture(t, ctx, src, grant, `printf x >> marker; printf ready; while [ ! -f done ]; do sleep 0.05; done; exit 23`)
	p, err := readExecPacket(stream)
	if err != nil || string(p.GetStdout()) != "ready" {
		t.Fatalf("start output = %v, %v", p, err)
	}
	queryGrant := grant
	queryGrant.statusOnly, queryGrant.startBefore = true, time.Time{}
	query := execTestSession(t, ctx, target, queryGrant)
	result, err := QueryExec(ctx, query, grant.operationID)
	if err != nil || result.GetState() != protocol.ExecOutcome_RUNNING {
		t.Fatalf("query before release = %v, %v", result, err)
	}
	if err := os.WriteFile(filepath.Join(grant.workdir, "done"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	// Wait for exit evidence to exist, without consuming the terminal stream DATA.
	waitExecReceipt(t, ctx, target, grant)
	_ = src.Close()
	query = execTestSession(t, ctx, target, queryGrant)
	result, err = QueryExec(ctx, query, grant.operationID)
	if err != nil || result.GetState() != protocol.ExecOutcome_EXITED || result.GetExitCode() != 23 {
		t.Fatalf("query after cut = %v, %v", result, err)
	}
	start := &protocol.ExecStart{Workdir: grant.workdir, Argv: []string{"sh", "-c", "printf x >> marker"}}
	_, err = StartExec(ctx, execTestSession(t, ctx, target, grant), grant.operationID, start, io.Discard, io.Discard)
	if err == nil {
		t.Fatal("replayed start was accepted")
	}
	marker, err := os.ReadFile(filepath.Join(grant.workdir, "marker"))
	if err != nil || string(marker) != "x" {
		t.Fatalf("marker = %q, %v", marker, err)
	}
	queryGrant.executionID = uuid.New()
	result, err = QueryExec(ctx, execTestSession(t, ctx, target, queryGrant), grant.operationID)
	if err != nil || result.GetState() != protocol.ExecOutcome_UNKNOWN || result.GetExitConfirmed() {
		t.Fatalf("other execution read receipt: %v, %v", result, err)
	}
}

// OPEN cannot grant itself a different operation or claim an execution scope.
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

func waitExecReceipt(t *testing.T, ctx context.Context, target *ExecTarget, grant execGrant) {
	t.Helper()
	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	for target.status(execKey{grant.executionID, grant.turnID, grant.operationID}).GetState() == protocol.ExecOutcome_RUNNING {
		select {
		case <-ctx.Done():
			t.Fatal("no exit receipt")
		case <-ticker.C:
		}
	}
}

func assertTerminated(t *testing.T, result *protocol.ExecOutcome, err error) {
	t.Helper()
	if err != nil || result.GetState() != protocol.ExecOutcome_UNKNOWN || !result.GetExitConfirmed() {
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
