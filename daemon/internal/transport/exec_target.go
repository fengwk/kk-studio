package transport

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	execLease        = 5 * time.Second
	execHeartbeat    = 2 * time.Second
	execHardLimit    = 5 * time.Minute
	execWriteLimit   = 10 * time.Second
	execCleanupLimit = 7 * time.Second
	execRetention    = 5 * time.Minute
	execCapacity     = 4096
)

// execGrant is trusted metadata from the relay authority, not inner OPEN data.
// The authority must keep startBefore fixed for the same operation across tickets.
// A query grant has no startBefore and must never admit a start.
type execGrant struct {
	executionID, turnID, operationID, workdir string
	statusOnly                                bool
	startBefore                               time.Time
}

type execKey struct{ executionID, turnID, operationID string }

type execReceipt struct {
	retainUntil time.Time
	result      *protocol.ExecOutcome // nil while the scope is running
}

// ExecTarget must be shared across relay sessions for one Daemon instance.
type ExecTarget struct {
	processes        native.Supervisor
	lease, hardLimit time.Duration
	mu               sync.Mutex
	receipts         map[execKey]execReceipt
}

func NewExecTarget(processes native.Supervisor) *ExecTarget {
	return &ExecTarget{processes: processes, lease: execLease, hardLimit: execHardLimit, receipts: make(map[execKey]execReceipt)}
}

func (t *ExecTarget) serve(ctx context.Context, stream *mux.Stream, grant execGrant) {
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	params := stream.Params()
	open := new(protocol.ExecOpen)
	if stream.Type() != execStreamType || stream.Priority() != execPriority || len(params) > execMaxOpen ||
		proto.Unmarshal(params, open) != nil || len(open.ProtoReflect().GetUnknown()) != 0 || open.Request == nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if !uuid.Canonical(grant.executionID) || !uuid.Canonical(grant.turnID) || !uuid.Canonical(grant.operationID) || open.OperationId != grant.operationID ||
		grant.statusOnly != (open.GetStatus() != nil) {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	key := execKey{grant.executionID, grant.turnID, grant.operationID}
	switch request := open.Request.(type) {
	case *protocol.ExecOpen_Status:
		if request.Status == nil || len(request.Status.ProtoReflect().GetUnknown()) != 0 {
			_ = stream.Reset(mux.RefusedStream)
			return
		}
		t.serveStatus(stream, key)
	case *protocol.ExecOpen_Start:
		start := request.Start
		if !validExecStart(start) || start.Workdir != grant.workdir || t.processes == nil || !t.reserve(key, grant.startBefore) {
			_ = stream.Reset(mux.RefusedStream)
			return
		}
		t.serveStart(stream, key, start, grant.startBefore)
	}
}

func validExecStart(start *protocol.ExecStart) bool {
	if start == nil || len(start.ProtoReflect().GetUnknown()) != 0 || !filepath.IsAbs(start.Workdir) ||
		strings.ContainsRune(start.Workdir, 0) || len(start.Argv) == 0 || start.Argv[0] == "" {
		return false
	}
	for _, arg := range start.Argv {
		if strings.ContainsRune(arg, 0) {
			return false
		}
	}
	return true
}

func (t *ExecTarget) reserve(key execKey, startBefore time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	now := time.Now()
	if !now.Before(startBefore) || startBefore.After(now.Add(30*time.Second)) {
		return false
	}
	for k, receipt := range t.receipts {
		if receipt.result != nil && !now.Before(receipt.retainUntil) {
			delete(t.receipts, k)
		}
	}
	if _, exists := t.receipts[key]; exists || len(t.receipts) >= execCapacity {
		return false
	}
	t.receipts[key] = execReceipt{retainUntil: startBefore.Add(t.hardLimit + execCleanupLimit + execRetention)}
	return true
}

func (t *ExecTarget) record(key execKey, result *protocol.ExecOutcome) {
	t.mu.Lock()
	defer t.mu.Unlock()
	receipt := t.receipts[key]
	receipt.result = result
	t.receipts[key] = receipt
}

func (t *ExecTarget) status(key execKey) *protocol.ExecOutcome {
	t.mu.Lock()
	defer t.mu.Unlock()
	receipt, ok := t.receipts[key]
	if !ok || (receipt.result != nil && !time.Now().Before(receipt.retainUntil)) {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	if receipt.result == nil {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_RUNNING}
	}
	return receipt.result
}

func (t *ExecTarget) serveStatus(stream *mux.Stream, key execKey) {
	_ = execWriteBounded(stream, func() error {
		if err := stream.Accept(nil); err != nil {
			return err
		}
		// A status query sends no DATA and must close its request side.
		var extra [1]byte
		if _, err := io.ReadFull(stream, extra[:]); err != io.EOF {
			return errExecWire
		}
		return finishExec(stream, t.status(key))
	})
}

func (t *ExecTarget) serveStart(stream *mux.Stream, key execKey, start *protocol.ExecStart, startBefore time.Time) {
	run, cancel := context.WithTimeout(stream.Context(), t.hardLimit)
	defer cancel()
	ack, stopAck := context.WithDeadline(run, minTime(startBefore, time.Now().Add(execWriteLimit)))
	resetAck := context.AfterFunc(ack, func() { _ = stream.Reset(mux.Cancel) })
	ackErr := stream.Accept(nil)
	ackValid := resetAck() && ack.Err() == nil
	stopAck()
	if ackErr != nil || !ackValid {
		t.record(key, &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED})
		_ = stream.Reset(mux.Cancel)
		return
	}

	// The lease ends on missed heartbeats, client FIN, or loss of the authorized relay.
	// Neither a new stream nor a status query can extend this scope's deadline.
	initialLease := time.Now().Add(t.lease)
	leaseDone := make(chan struct{})
	go func() {
		defer close(leaseDone)
		watchExecLease(run, cancel, stream, initialLease, t.lease)
	}()
	result := t.run(run, cancel, stream, start)
	t.record(key, result)
	_ = execWriteBounded(stream, func() error {
		if err := finishExec(stream, result); err != nil {
			return err
		}
		<-stream.Context().Done() // wait for peer FIN before dropping lease reader
		return nil
	})
	cancel()
	<-leaseDone
}

func watchExecLease(ctx context.Context, cancel context.CancelFunc, stream *mux.Stream, deadline time.Time, lease time.Duration) {
	defer cancel()
	var mu sync.Mutex
	timer := time.AfterFunc(time.Until(deadline), func() {
		mu.Lock()
		defer mu.Unlock()
		if !time.Now().Before(deadline) {
			cancel()
		}
	})
	defer timer.Stop()
	for ctx.Err() == nil {
		p, err := readExecPacket(stream)
		if err != nil {
			return
		}
		renew := p.GetRenew()
		if renew == nil || len(renew.ProtoReflect().GetUnknown()) != 0 {
			_ = stream.Reset(mux.ProtocolError)
			return
		}
		mu.Lock()
		now := time.Now()
		if !now.Before(deadline) {
			mu.Unlock()
			return // a late renewal cannot resurrect an expired lease
		}
		deadline = now.Add(lease)
		timer.Reset(lease)
		mu.Unlock()
	}
}

func (t *ExecTarget) run(ctx context.Context, cancel context.CancelFunc, stream *mux.Stream, start *protocol.ExecStart) *protocol.ExecOutcome {
	unknown := &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	if ctx.Err() != nil {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}
	}
	process, err := t.processes.Start(ctx, native.ProcessSpec{
		Executable: start.Argv[0], Args: start.Argv[1:], Directory: start.Workdir,
		Env:                      []string{executionipc.HandleEnv + "=", executionipc.AddressEnv + "="},
		TrackDetachedDescendants: true,
	})
	if err != nil {
		if errors.Is(err, native.ErrScopeNotConverged) {
			return unknown
		}
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}
	}

	var readers sync.WaitGroup
	var writes sync.Mutex
	for i, pipe := range []io.ReadCloser{process.Stdout(), process.Stderr()} {
		readers.Go(func() {
			defer pipe.Close()
			buf := make([]byte, execOutputChunk)
			for ctx.Err() == nil {
				n, err := pipe.Read(buf)
				if n > 0 {
					p := &protocol.ExecPacket{Body: &protocol.ExecPacket_Stdout{Stdout: buf[:n]}}
					if i == 1 {
						p.Body = &protocol.ExecPacket_Stderr{Stderr: buf[:n]}
					}
					writes.Lock()
					if ctx.Err() != nil {
						writes.Unlock()
						return
					}
					sendErr := execWriteBounded(stream, func() error { return writeExecPacket(stream, p) })
					writes.Unlock()
					if sendErr != nil {
						cancel()
						return
					}
				}
				if err != nil {
					if !errors.Is(err, io.EOF) && !errors.Is(err, os.ErrClosed) {
						cancel()
					}
					return
				}
			}
		})
	}
	readers.Go(func() {
		defer process.Stdin().Close()
		if len(start.Stdin) != 0 {
			// A command is allowed to exit without consuming all of stdin.
			_, _ = process.Stdin().Write(start.Stdin)
		}
	})
	pipesDone := make(chan struct{})
	go func() { readers.Wait(); close(pipesDone) }()
	select {
	case <-pipesDone:
		if exit, err := process.Wait(ctx); err == nil {
			if exit.Code != nil && *exit.Code >= 0 && uint64(*exit.Code) <= uint64(^uint32(0)) {
				code := uint32(*exit.Code)
				return &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED, ExitCode: &code}
			}
			return &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}
		}
	case <-ctx.Done():
	}
	cleanup, stop := context.WithTimeout(context.Background(), execCleanupLimit)
	defer stop()
	if process.Terminate(cleanup, 0) == nil {
		unknown = &protocol.ExecOutcome{State: protocol.ExecOutcome_TERMINATED}
	}
	// Even if convergence failed, do not leave pipe consumers behind.
	cancel()
	_ = process.Stdin().Close()
	_ = process.Stdout().Close()
	_ = process.Stderr().Close()
	<-pipesDone
	return unknown
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

func finishExec(stream *mux.Stream, result *protocol.ExecOutcome) error {
	if err := writeExecPacket(stream, &protocol.ExecPacket{Body: &protocol.ExecPacket_Outcome{Outcome: result}}); err != nil {
		return err
	}
	return stream.CloseWrite()
}

// Flow control must not leave an exec handler blocked indefinitely on an abandoned reader.
func execWriteBounded(stream *mux.Stream, write func() error) error {
	timer := time.AfterFunc(execWriteLimit, func() { _ = stream.Reset(mux.Cancel) })
	defer timer.Stop()
	err := write()
	if err != nil {
		_ = stream.Reset(mux.Cancel)
	}
	return err
}
