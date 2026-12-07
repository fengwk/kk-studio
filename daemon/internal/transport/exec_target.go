package transport

import (
	"context"
	"errors"
	"io"
	"log"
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
	execStartWindow  = 25 * time.Second
)

// execGrant is trusted metadata from the relay authority, not inner OPEN data.
// The authority must keep startBefore fixed for the same operation across tickets.
type execGrant struct {
	executionID, turnID, operationID, workdir string
	startBefore                               time.Time
}

type execKey struct{ executionID, turnID, operationID string }

type execReceipt struct {
	startBefore time.Time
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
	if !uuid.Canonical(grant.executionID) || !uuid.Canonical(grant.turnID) || !uuid.Canonical(grant.operationID) || open.OperationId != grant.operationID {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	start, ok := open.Request.(*protocol.ExecOpen_Start)
	if !ok || start.Start == nil || start.Start.Workdir != grant.workdir {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	key := execKey{grant.executionID, grant.turnID, grant.operationID}
	admitted, existing := t.reserve(key, grant.startBefore, time.Now())
	if !admitted {
		if existing != nil && existing.GetState() != protocol.ExecOutcome_RUNNING {
			if acceptExecBounded(stream.Context(), stream, time.Now().Add(execWriteLimit)) {
				_ = execWriteBounded(stream, func() error { return finishExec(stream, existing) })
				return
			}
		}
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if !validExecStart(start.Start) || t.processes == nil {
		result := &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}
		t.record(key, result)
		if acceptExecBounded(stream.Context(), stream, time.Now().Add(execWriteLimit)) {
			_ = execWriteBounded(stream, func() error { return finishExec(stream, result) })
		} else {
			_ = stream.Reset(mux.Cancel)
		}
		return
	}
	t.serveStart(stream, key, start.Start, execDeadline(grant.startBefore))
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

func (t *ExecTarget) reserve(key execKey, startBefore, now time.Time) (bool, *protocol.ExecOutcome) {
	t.mu.Lock()
	for k, receipt := range t.receipts {
		if receipt.result != nil && !now.Before(receipt.retainUntil) {
			delete(t.receipts, k)
		}
	}
	if receipt, exists := t.receipts[key]; exists {
		t.mu.Unlock()
		if !receipt.startBefore.Equal(startBefore) {
			return false, nil
		}
		if receipt.result == nil {
			return false, &protocol.ExecOutcome{State: protocol.ExecOutcome_RUNNING}
		}
		return false, proto.Clone(receipt.result).(*protocol.ExecOutcome)
	}
	lower, deadline := execAdmissionWindow(startBefore)
	if now.Before(lower) {
		skew := boundedSkewMillis(now.Sub(deadline))
		t.mu.Unlock()
		log.Printf("exec target admission rejected reason=clock_window skew_ms=%d", skew)
		return false, nil
	}
	if !now.Before(deadline.Add(targetEvidenceTail)) {
		skew := boundedSkewMillis(now.Sub(deadline))
		t.mu.Unlock()
		log.Printf("exec target admission rejected reason=evidence_tail_closed skew_ms=%d", skew)
		return false, nil
	}
	retainUntil := deadline.Add(t.hardLimit + execCleanupLimit + execRetention)
	if !now.Before(deadline) {
		if len(t.receipts) >= execCapacity {
			t.mu.Unlock()
			return false, nil
		}
		result := &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}
		t.receipts[key] = execReceipt{startBefore: startBefore, retainUntil: retainUntil, result: result}
		t.mu.Unlock()
		log.Printf("exec target admission rejected reason=deadline_expired skew_ms=%d", boundedSkewMillis(now.Sub(deadline)))
		return false, proto.Clone(result).(*protocol.ExecOutcome)
	}
	if len(t.receipts) >= execCapacity {
		t.mu.Unlock()
		return false, nil
	}
	t.receipts[key] = execReceipt{startBefore: startBefore, retainUntil: retainUntil}
	t.mu.Unlock()
	return true, nil
}

func execAdmissionWindow(startBefore time.Time) (time.Time, time.Time) {
	return startBefore.Add(-execStartWindow - targetClockSkew), startBefore.Add(targetClockSkew)
}

func boundedSkewMillis(skew time.Duration) int64 {
	const maxSkewMillis = int64(10 * 60 * 1000)
	millis := skew.Milliseconds()
	if millis > maxSkewMillis {
		return maxSkewMillis
	}
	if millis < -maxSkewMillis {
		return -maxSkewMillis
	}
	return millis
}

func acceptExecBounded(ctx context.Context, stream *mux.Stream, deadline time.Time) bool {
	ack, cancel := context.WithDeadline(ctx, minTime(deadline, time.Now().Add(execWriteLimit)))
	defer cancel()
	reset := context.AfterFunc(ack, func() { _ = stream.Reset(mux.Cancel) })
	err := stream.Accept(nil)
	valid := reset() && ack.Err() == nil
	return err == nil && valid
}

func execDeadline(startBefore time.Time) time.Time {
	return startBefore.Add(targetClockSkew)
}

func (t *ExecTarget) record(key execKey, result *protocol.ExecOutcome) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	receipt, exists := t.receipts[key]
	if !exists || receipt.result != nil {
		return false
	}
	receipt.result = proto.Clone(result).(*protocol.ExecOutcome)
	t.receipts[key] = receipt
	return true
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

func (t *ExecTarget) serveStart(stream *mux.Stream, key execKey, start *protocol.ExecStart, startBefore time.Time) {
	run, cancel := context.WithTimeout(stream.Context(), t.hardLimit)
	defer cancel()
	if !acceptExecBounded(run, stream, startBefore) {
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
	result := t.run(run, cancel, stream, start, startBefore)
	if !t.record(key, result) {
		result = t.status(key)
	}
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

func (t *ExecTarget) run(ctx context.Context, cancel context.CancelFunc, stream *mux.Stream, start *protocol.ExecStart, deadline time.Time) *protocol.ExecOutcome {
	unknown := &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	if ctx.Err() != nil {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}
	}
	if !time.Now().Before(deadline) {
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
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_TERMINATED}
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
