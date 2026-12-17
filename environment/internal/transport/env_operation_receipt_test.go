package transport

import (
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

type receiptGrantState map[string]bool

func (s receiptGrantState) hasStreamGrant(kind, reference string) bool {
	return s[kind+"/"+reference]
}

func TestExecReceiptReconciliationUsesGrantAbsenceOnlyForUnrecordedOperation(t *testing.T) {
	target := NewExecTarget(nil)
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	key := execKey{execution, turn, operation}
	query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: execution, TurnId: turn, OperationId: operation}

	grants := receiptGrantState{"exec/" + operation: true}
	got := receiptForOperation(grants, target, nil, query).GetExec()
	if got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("unknown with active grant = %s; want UNKNOWN", got.GetState())
	}

	grants["exec/"+operation] = false
	got = receiptForOperation(grants, target, nil, query).GetExec()
	if got.GetState() != protocol.ExecOutcome_NOT_STARTED {
		t.Fatalf("unknown without grant = %s; want NOT_STARTED", got.GetState())
	}
	if got := target.status(key); got.GetState() != protocol.ExecOutcome_NOT_STARTED {
		t.Fatalf("absence evidence was not retained: %s", got.GetState())
	}

	expired := NewExecTarget(nil)
	expired.receipts[key] = execReceipt{
		retainUntil: time.Now().Add(-time.Second), result: &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED},
	}
	if got := receiptForOperation(grants, expired, nil, query).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("expired known receipt = %s; want UNKNOWN, not NOT_STARTED", got.GetState())
	}

	for _, state := range []protocol.ExecOutcome_State{protocol.ExecOutcome_RUNNING, protocol.ExecOutcome_UNKNOWN, protocol.ExecOutcome_EXITED} {
		t.Run(state.String(), func(t *testing.T) {
			fresh := NewExecTarget(nil)
			if admitted, _ := fresh.reserve(key, time.Now()); !admitted {
				t.Fatal("failed to reserve operation")
			}
			if state != protocol.ExecOutcome_RUNNING && !fresh.record(key, &protocol.ExecOutcome{State: state}) {
				t.Fatal("failed to record existing receipt")
			}
			got := receiptForOperation(grants, fresh, nil, query).GetExec()
			if got.GetState() != state {
				t.Fatalf("receipt with absent grant = %s; want preserved %s", got.GetState(), state)
			}
		})
	}
}

func TestExecGrantAbsenceDoesNotForgetAdmittedReference(t *testing.T) {
	target := NewExecTarget(nil)
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	key := execKey{execution, turn, operation}
	if admitted, _ := target.reserve(key, time.Now()); !admitted {
		t.Fatal("failed to reserve operation")
	}
	if !target.record(key, &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}) {
		t.Fatal("failed to record completed operation")
	}

	grants := receiptGrantState{}
	otherScope := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: uuid.New(), TurnId: turn, OperationId: operation}
	if got := receiptForOperation(grants, target, nil, otherScope).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("same reference under another scope = %s; want UNKNOWN", got.GetState())
	}

	target.mu.Lock()
	delete(target.receipts, key)
	target.mu.Unlock()
	if got := receiptForOperation(grants, target, nil, &protocol.EnvOperationKey{
		Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: execution, TurnId: turn, OperationId: operation,
	}).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("evicted receipt with known admitted reference = %s; want UNKNOWN", got.GetState())
	}
}

func TestExecReceiptHistoryCapacityFailsClosed(t *testing.T) {
	target := NewExecTarget(nil)
	target.mu.Lock()
	for i := range execCapacity {
		target.rememberReferenceLocked(string(rune(i + 1)))
	}
	target.mu.Unlock()
	key := execKey{uuid.New(), uuid.New(), uuid.New()}
	got := target.statusOrNotStarted(key, true)
	if got.GetState() != protocol.ExecOutcome_UNKNOWN || !target.historyIncomplete {
		t.Fatalf("history overflow = %s, incomplete=%t; want UNKNOWN and incomplete history", got.GetState(), target.historyIncomplete)
	}
	got = target.statusOrNotStarted(execKey{uuid.New(), uuid.New(), uuid.New()}, true)
	if got.GetState() != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("incomplete history allowed absence inference: %s", got.GetState())
	}
}

func TestGrantAdmissionIsRecordedBeforeCapabilityHandlerRuns(t *testing.T) {
	grants := receiptGrantState{}
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	exec := NewExecTarget(nil)
	key := execKey{execution, turn, operation}
	if !exec.markAdmitted(key) {
		t.Fatal("failed to record base exec admission")
	}
	execQuery := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: execution, TurnId: turn, OperationId: operation}
	if got := receiptForOperation(grants, exec, nil, execQuery).GetExec().GetState(); got != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("exec admitted before handler with absent grant = %s; want UNKNOWN", got)
	}
	if admitted, _ := exec.reserve(key, time.Now()); !admitted {
		t.Fatal("capability handler could not consume its base admission marker")
	}

	copyOperation := uuid.New()
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	if !manager.MarkCopyAdmitted(execution, turn, copyOperation) {
		t.Fatal("failed to record base copy admission")
	}
	copyQuery := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, SourceExecutionId: execution, TurnId: turn, OperationId: copyOperation}
	if got := receiptForOperation(grants, nil, manager, copyQuery).GetCopy(); got != protocol.EnvOperationReceipt_UNKNOWN {
		t.Fatalf("copy admitted before handler with absent grant = %s; want UNKNOWN", got)
	}
	if status, started := manager.BeginCopy(execution, turn, copyOperation); status != temp.CopyPending || !started {
		t.Fatalf("copy handler could not consume its base admission marker: %s, %t", status, started)
	}
}

func TestCopyReceiptExpiryAndControllerReconnectFailClosed(t *testing.T) {
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, SourceExecutionId: execution, TurnId: turn, OperationId: operation}
	grants := receiptGrantState{"file/" + operation: true}

	got := receiptForOperation(grants, nil, manager, query).GetCopy()
	if got != protocol.EnvOperationReceipt_UNKNOWN {
		t.Fatalf("unknown with active grant = %s; want UNKNOWN", got)
	}
	grants["file/"+operation] = false
	got = receiptForOperation(grants, nil, manager, query).GetCopy()
	if got != protocol.EnvOperationReceipt_NOT_STARTED {
		t.Fatalf("never-admitted copy without grant = %s; want NOT_STARTED", got)
	}
	grants["file/"+operation] = true
	if got := receiptForOperation(grants, nil, manager, query).GetCopy(); got != protocol.EnvOperationReceipt_NOT_STARTED {
		t.Fatalf("absence receipt did not survive grant renewal/controller reconnect: %s", got)
	}
	grants["file/"+operation] = false

	for _, state := range []string{temp.CopyPending, temp.CopyUnknown, temp.CopyComplete, temp.CopyNotStarted} {
		t.Run(state, func(t *testing.T) {
			fresh, err := temp.Open(t.TempDir(), uuid.New())
			if err != nil {
				t.Fatal(err)
			}
			if state == temp.CopyNotStarted {
				if got := fresh.ReconcileCopyAbsent(execution, turn, operation); got != state {
					t.Fatalf("absence reconciliation = %s; want %s", got, state)
				}
			} else {
				if status, started := fresh.BeginCopy(execution, turn, operation); !started || status != temp.CopyPending {
					t.Fatalf("BeginCopy = %s, %t", status, started)
				}
				if state != temp.CopyPending {
					fresh.FinishCopy(execution, turn, operation, state)
				}
			}
			got := receiptForOperation(grants, nil, fresh, query).GetCopy()
			want := protocol.EnvOperationReceipt_CopyOutcome_value[state]
			if got != protocol.EnvOperationReceipt_CopyOutcome(want) {
				t.Fatalf("receipt with absent grant = %s; want preserved %s", got, state)
			}
		})
	}
}
