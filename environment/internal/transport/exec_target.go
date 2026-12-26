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

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	execLease        = 5 * time.Second
	execHeartbeat    = 2 * time.Second
	execHardLimit    = 24 * time.Hour
	execWriteLimit   = 10 * time.Second
	execCleanupLimit = 7 * time.Second
	execRetention    = 5 * time.Minute
	execCapacity     = 4096
)

type execKey struct{ executionID, turnID, operationID string }

type execReceipt struct {
	retainUntil time.Time
	result      *protocol.ExecOutcome // nil while the scope is running
}

// ExecTarget must be shared across relay sessions for one Daemon instance.
type ExecTarget struct {
	processes         native.Supervisor
	lease, hardLimit  time.Duration
	mu                sync.Mutex
	receipts          map[execKey]execReceipt
	admitted          map[execKey]int
	history           map[string]struct{}
	historyOrder      []string
	historyNext       int
	historyIncomplete bool
}

func NewExecTarget(processes native.Supervisor) *ExecTarget {
	return &ExecTarget{
		processes: processes, lease: execLease, hardLimit: execHardLimit,
		receipts: make(map[execKey]execReceipt), admitted: make(map[execKey]int), history: make(map[string]struct{}),
	}
}

// ServePeer decodes an admitted exec grant and serves its operation.
func (t *ExecTarget) ServePeer(ctx context.Context, stream *mux.Stream, reference string, _ uint64, params, scope []byte) {
	var grant protocol.ExecStreamGrant
	if proto.Unmarshal(scope, &grant) != nil {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	var admittedKey *execKey
	if len(grant.ProtoReflect().GetUnknown()) == 0 && uuid.Canonical(grant.GetExecutionId()) &&
		uuid.Canonical(grant.GetTurnId()) && uuid.Canonical(reference) {
		key := execKey{grant.GetExecutionId(), grant.GetTurnId(), reference}
		admittedKey = &key
	}
	reserved := false
	defer func() {
		if !reserved && admittedKey != nil {
			t.releaseAdmitted(*admittedKey)
		}
	}()
	t.serveWithReserveHook(ctx, stream, reference, params, &grant, func() {
		reserved = true
	})
}

func (t *ExecTarget) serve(ctx context.Context, stream *mux.Stream, reference string, params []byte, grant *protocol.ExecStreamGrant) {
	t.serveWithReserveHook(ctx, stream, reference, params, grant, nil)
}

func (t *ExecTarget) serveWithReserveHook(ctx context.Context, stream *mux.Stream, reference string, params []byte, grant *protocol.ExecStreamGrant, onReserve func()) {
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	if ctx.Err() != nil {
		_ = stream.Reset(mux.Cancel)
		return
	}
	open := new(protocol.ExecOpen)
	if stream.Type() != execStreamType || stream.Priority() != execPriority || len(params) > execMaxOpen ||
		proto.Unmarshal(params, open) != nil || len(open.ProtoReflect().GetUnknown()) != 0 || open.Request == nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if grant == nil || len(grant.ProtoReflect().GetUnknown()) != 0 || !uuid.Canonical(grant.ExecutionId) ||
		!uuid.Canonical(grant.TurnId) || !uuid.Canonical(reference) {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	start, ok := open.Request.(*protocol.ExecOpen_Start)
	if !ok || start.Start == nil || start.Start.Workdir != grant.Workdir {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if ctx.Err() != nil {
		_ = stream.Reset(mux.Cancel)
		return
	}
	key := execKey{grant.ExecutionId, grant.TurnId, reference}
	admitted, existing := t.reserve(key, time.Now())
	if onReserve != nil {
		onReserve()
	}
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
	t.serveStart(stream, key, start.Start)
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

// RecordPeerAdmission preserves receipt evidence before scheduling the exec handler.
func (t *ExecTarget) RecordPeerAdmission(reference string, scope []byte) bool {
	var grant protocol.ExecStreamGrant
	if proto.Unmarshal(scope, &grant) != nil || len(grant.ProtoReflect().GetUnknown()) != 0 ||
		!uuid.Canonical(grant.GetExecutionId()) || !uuid.Canonical(grant.GetTurnId()) || !uuid.Canonical(reference) {
		return t.markReferenceAdmitted(reference)
	}
	return t.markAdmitted(execKey{grant.GetExecutionId(), grant.GetTurnId(), reference})
}
func (t *ExecTarget) markReferenceAdmitted(reference string) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if _, exists := t.history[reference]; exists {
		return true
	}
	t.rememberReferenceLocked(reference)
	return true
}

func (t *ExecTarget) markAdmitted(key execKey) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	now := time.Now()
	for existingKey, receipt := range t.receipts {
		if receipt.result != nil && !now.Before(receipt.retainUntil) {
			delete(t.receipts, existingKey)
		}
	}
	if _, exists := t.receipts[key]; exists {
		return true
	}
	if count := t.admitted[key]; count > 0 {
		t.admitted[key] = count + 1
		return true
	}
	if _, previouslySeen := t.history[key.operationID]; previouslySeen || len(t.receipts)+len(t.admitted) >= execCapacity {
		return false
	}
	if t.admitted == nil {
		t.admitted = make(map[execKey]int)
	}
	t.admitted[key] = 1
	return true
}

func (t *ExecTarget) releaseAdmitted(key execKey) {
	t.mu.Lock()
	defer t.mu.Unlock()
	count := t.admitted[key]
	if count <= 1 {
		delete(t.admitted, key)
		return
	}
	t.admitted[key] = count - 1
}

func (t *ExecTarget) reserve(key execKey, now time.Time) (bool, *protocol.ExecOutcome) {
	t.mu.Lock()
	for k, receipt := range t.receipts {
		if receipt.result != nil && !now.Before(receipt.retainUntil) {
			delete(t.receipts, k)
		}
	}
	if receipt, exists := t.receipts[key]; exists {
		t.mu.Unlock()
		if receipt.result == nil {
			return false, &protocol.ExecOutcome{State: protocol.ExecOutcome_RUNNING}
		}
		return false, proto.Clone(receipt.result).(*protocol.ExecOutcome)
	}
	if t.admitted[key] > 0 {
		delete(t.admitted, key)
	}
	if _, previouslySeen := t.history[key.operationID]; previouslySeen {
		t.mu.Unlock()
		return false, &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	retainUntil := now.Add(t.hardLimit + execCleanupLimit + execRetention)
	if len(t.receipts)+len(t.admitted) >= execCapacity {
		t.mu.Unlock()
		return false, nil
	}
	t.rememberReferenceLocked(key.operationID)
	t.receipts[key] = execReceipt{retainUntil: retainUntil}
	t.mu.Unlock()
	return true, nil
}

func acceptExecBounded(ctx context.Context, stream *mux.Stream, deadline time.Time) bool {
	ack, cancel := context.WithDeadline(ctx, minTime(deadline, time.Now().Add(execWriteLimit)))
	defer cancel()
	reset := context.AfterFunc(ack, func() { _ = stream.Reset(mux.Cancel) })
	err := stream.Accept(nil)
	valid := reset() && ack.Err() == nil
	return err == nil && valid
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
	return t.statusLocked(key, time.Now())
}

// statusOrNotStarted seals an unrecorded operation only when the server settles its start.
// The lock makes that decision atomic with reserve and never overwrites this operation's receipt.
func (t *ExecTarget) statusOrNotStarted(key execKey, settle bool) *protocol.ExecOutcome {
	t.mu.Lock()
	defer t.mu.Unlock()
	now := time.Now()
	if receipt, exists := t.receipts[key]; exists {
		if receipt.result == nil {
			return &protocol.ExecOutcome{State: protocol.ExecOutcome_RUNNING}
		}
		if !now.Before(receipt.retainUntil) {
			return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
		}
		return proto.Clone(receipt.result).(*protocol.ExecOutcome)
	}
	if !settle || t.historyIncomplete {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	if t.admitted[key] > 0 {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	if _, previouslySeen := t.history[key.operationID]; previouslySeen {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	for existingKey, receipt := range t.receipts {
		if receipt.result != nil && !now.Before(receipt.retainUntil) {
			delete(t.receipts, existingKey)
		}
	}
	if len(t.receipts)+len(t.admitted) >= execCapacity || !t.rememberReferenceLocked(key.operationID) {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	outcome := &protocol.ExecOutcome{State: protocol.ExecOutcome_NOT_STARTED}
	t.receipts[key] = execReceipt{
		retainUntil: now.Add(t.hardLimit + execCleanupLimit + execRetention),
		result:      proto.Clone(outcome).(*protocol.ExecOutcome),
	}
	return outcome
}

// rememberReferenceLocked retains recent dedup evidence in a bounded ring. Once
// the ring turns over, missing history cannot prove absence, but new operations
// can still be admitted. A sufficiently old duplicate may no longer be detected.
func (t *ExecTarget) rememberReferenceLocked(reference string) bool {
	if t.history == nil {
		t.history = make(map[string]struct{})
	}
	if _, exists := t.history[reference]; exists {
		return true
	}
	if len(t.history) == execCapacity {
		oldest := t.historyOrder[t.historyNext]
		delete(t.history, oldest)
		t.historyOrder[t.historyNext] = reference
		t.historyNext = (t.historyNext + 1) % execCapacity
		t.historyIncomplete = true
		t.history[reference] = struct{}{}
		return false
	}
	t.history[reference] = struct{}{}
	t.historyOrder = append(t.historyOrder, reference)
	return true
}

func (t *ExecTarget) statusLocked(key execKey, now time.Time) *protocol.ExecOutcome {
	receipt, ok := t.receipts[key]
	if !ok || (receipt.result != nil && !now.Before(receipt.retainUntil)) {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
	}
	if receipt.result == nil {
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_RUNNING}
	}
	return receipt.result
}

func (t *ExecTarget) serveStart(stream *mux.Stream, key execKey, start *protocol.ExecStart) {
	run, cancel := context.WithTimeout(stream.Context(), t.hardLimit)
	defer cancel()
	if !acceptExecBounded(run, stream, time.Now().Add(execWriteLimit)) {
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
		return &protocol.ExecOutcome{State: protocol.ExecOutcome_TERMINATED}
	}
	_ = process.Stdin().Close() // The command reads an empty stdin.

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
