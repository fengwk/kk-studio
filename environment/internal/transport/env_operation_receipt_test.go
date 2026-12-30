package transport

import (
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

// Checks observation versus settlement for an unrecorded exec and its later admission.
func TestExecReceiptObserveAndSettle(t *testing.T) {
	for _, settle := range []bool{false, true} {
		t.Run(map[bool]string{false: "observe", true: "settle"}[settle], func(t *testing.T) {
			target := NewExecTarget(nil)
			execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
			key := execKey{execution, turn, operation}
			query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: execution, ControlId: turn, OperationId: operation}
			got := receiptForOperation(target, nil, query, settle).GetExec()
			if settle {
				if got.GetState() != protocol.ExecOutcome_NOT_STARTED {
					t.Fatalf("settled absent exec = %s; want NOT_STARTED", got.GetState())
				}
				if admitted, _ := target.reserve(key, time.Now()); admitted {
					t.Fatal("reserve admitted settled absent exec")
				}
			} else {
				if got.GetState() != protocol.ExecOutcome_UNKNOWN {
					t.Fatalf("observed absent exec = %s; want UNKNOWN", got.GetState())
				}
				if admitted, _ := target.reserve(key, time.Now()); !admitted {
					t.Fatal("reserve refused observed, unsettled exec")
				}
			}
		})
	}
}

// Checks that an instance without an exec target only observes absent exec, and settles it as NOT_STARTED.
func TestExecReceiptWithoutExecTarget(t *testing.T) {
	query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(), OperationId: nextNumericTestID()}
	if got := receiptForOperation(nil, nil, query, false).GetExec().GetState(); got != protocol.ExecOutcome_UNKNOWN {
		t.Fatalf("observed exec without target = %s; want UNKNOWN", got)
	}
	if got := receiptForOperation(nil, nil, query, true).GetExec().GetState(); got != protocol.ExecOutcome_NOT_STARTED {
		t.Fatalf("settled exec without target = %s; want NOT_STARTED", got)
	}
}

// Checks expiry, scope, history capacity, and preservation of known exec receipts in both modes.
func TestExecReceiptPreservesEvidence(t *testing.T) {
	for _, settle := range []bool{false, true} {
		t.Run(map[bool]string{false: "observe", true: "settle"}[settle], func(t *testing.T) {
			target := NewExecTarget(nil)
			execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
			key := execKey{execution, turn, operation}
			if admitted, _ := target.reserve(key, time.Now()); !admitted || !target.record(key, &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}) {
				t.Fatal("failed to create completed reference")
			}
			query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: execution, ControlId: turn, OperationId: operation}

			expired := NewExecTarget(nil)
			expired.receipts[key] = execReceipt{retainUntil: time.Now().Add(-time.Second), result: &protocol.ExecOutcome{State: protocol.ExecOutcome_EXITED}}
			if got := receiptForOperation(expired, nil, query, settle).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
				t.Fatalf("expired receipt = %s; want UNKNOWN", got.GetState())
			}
			otherScope := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: nextNumericTestID(), ControlId: turn, OperationId: operation}
			if got := receiptForOperation(target, nil, otherScope, settle).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
				t.Fatalf("same reference under another scope = %s; want UNKNOWN", got.GetState())
			}
			target.mu.Lock()
			delete(target.receipts, key)
			target.mu.Unlock()
			if got := receiptForOperation(target, nil, query, settle).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
				t.Fatalf("evicted receipt with known admitted reference = %s; want UNKNOWN", got.GetState())
			}
			if admitted, _ := target.reserve(key, time.Now()); admitted {
				t.Fatal("reserve admitted evicted but known reference")
			}
			for _, state := range []protocol.ExecOutcome_State{protocol.ExecOutcome_RUNNING, protocol.ExecOutcome_UNKNOWN, protocol.ExecOutcome_EXITED} {
				fresh := NewExecTarget(nil)
				if admitted, _ := fresh.reserve(key, time.Now()); !admitted {
					t.Fatal("failed to reserve operation")
				}
				if state != protocol.ExecOutcome_RUNNING && !fresh.record(key, &protocol.ExecOutcome{State: state}) {
					t.Fatal("failed to record existing receipt")
				}
				if got := receiptForOperation(fresh, nil, query, settle).GetExec(); got.GetState() != state {
					t.Errorf("receipt = %s; want preserved %s", got.GetState(), state)
				}
			}
			history := NewExecTarget(nil)
			history.mu.Lock()
			for i := range execCapacity {
				history.rememberReferenceLocked(int64(i + 1))
			}
			history.mu.Unlock()
			missing := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(), OperationId: nextNumericTestID()}
			if got := receiptForOperation(history, nil, missing, true).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN || !history.historyIncomplete {
				t.Fatalf("overflow receipt = %s, incomplete=%t; want UNKNOWN and incomplete history", got.GetState(), history.historyIncomplete)
			}
			if got := receiptForOperation(history, nil, &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(), OperationId: nextNumericTestID()}, true).GetExec(); got.GetState() != protocol.ExecOutcome_UNKNOWN {
				t.Fatalf("subsequent receipt with incomplete history = %s; want UNKNOWN", got.GetState())
			}
		})
	}
}

// Checks pre-handler exec admissions remain UNKNOWN and can be consumed in both modes.
func TestExecReceiptBeforeHandler(t *testing.T) {
	for _, settle := range []bool{false, true} {
		t.Run(map[bool]string{false: "observe", true: "settle"}[settle], func(t *testing.T) {
			exec := NewExecTarget(nil)
			key := execKey{nextNumericTestID(), nextNumericTestID(), nextNumericTestID()}
			if !exec.markAdmitted(key) {
				t.Fatal("failed to record admission")
			}
			query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: key.executionID, ControlId: key.controlID, OperationId: key.operationID}
			if got := receiptForOperation(exec, nil, query, settle).GetExec().GetState(); got != protocol.ExecOutcome_UNKNOWN {
				t.Fatalf("pre-handler receipt = %s; want UNKNOWN", got)
			}
			if admitted, _ := exec.reserve(key, time.Now()); !admitted {
				t.Fatal("handler could not consume its pre-recorded admission")
			}
		})
	}
}

// Checks local and remotely admitted copy starts across observation and settlement.
func TestCopyReceiptObserveAndSettleAdmission(t *testing.T) {
	for _, settle := range []bool{false, true} {
		for _, remote := range []bool{false, true} {
			t.Run(map[bool]string{false: "observe", true: "settle"}[settle]+"/"+map[bool]string{false: "local", true: "remote"}[remote], func(t *testing.T) {
				manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
				if err != nil {
					t.Fatal(err)
				}
				execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
				query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, SourceExecutionId: execution, ControlId: turn, OperationId: operation}
				got := receiptForOperation(nil, manager, query, settle).GetCopy()
				want := protocol.EnvOperationReceipt_UNKNOWN
				if settle {
					want = protocol.EnvOperationReceipt_NOT_STARTED
				}
				if got != want {
					t.Fatalf("receipt = %s; want %s", got, want)
				}
				if remote && !manager.MarkCopyAdmitted(execution, turn, operation) {
					t.Fatal("active grant admission was refused")
				}
				status, started := manager.BeginCopy(execution, turn, operation)
				if settle {
					if started || status != temp.CopyNotStarted {
						t.Fatalf("BeginCopy after settlement = %s, %t; want NOT_STARTED, false", status, started)
					}
				} else if !started || status != temp.CopyPending {
					t.Fatalf("BeginCopy after observation = %s, %t; want PENDING, true", status, started)
				}
			})
		}
	}
}

// Checks that known copy states are preserved in observe and settle modes.
func TestCopyReceiptPreservesKnownStates(t *testing.T) {
	for _, settle := range []bool{false, true} {
		t.Run(map[bool]string{false: "observe", true: "settle"}[settle], func(t *testing.T) {
			for _, state := range []string{temp.CopyPending, temp.CopyUnknown, temp.CopyComplete, temp.CopyNotStarted} {
				manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
				if err != nil {
					t.Fatal(err)
				}
				execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
				if state == temp.CopyNotStarted {
					manager.ReconcileCopyAbsent(execution, turn, operation)
				} else {
					if status, started := manager.BeginCopy(execution, turn, operation); !started || status != temp.CopyPending {
						t.Fatalf("BeginCopy = %s, %t", status, started)
					}
					if state != temp.CopyPending {
						manager.FinishCopy(execution, turn, operation, state)
					}
				}
				query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, SourceExecutionId: execution, ControlId: turn, OperationId: operation}
				got := receiptForOperation(nil, manager, query, settle).GetCopy()
				want := protocol.EnvOperationReceipt_CopyOutcome(protocol.EnvOperationReceipt_CopyOutcome_value[state])
				if got != want {
					t.Errorf("receipt = %s; want preserved %s", got, state)
				}
			}
		})
	}
}

// Checks a pre-handler copy admission remains consumable after observation and settlement.
func TestCopyReceiptBeforeHandler(t *testing.T) {
	for _, settle := range []bool{false, true} {
		t.Run(map[bool]string{false: "observe", true: "settle"}[settle], func(t *testing.T) {
			manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
			if err != nil {
				t.Fatal(err)
			}
			execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
			if !manager.MarkCopyAdmitted(execution, turn, operation) {
				t.Fatal("failed to record pre-handler admission")
			}
			query := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, SourceExecutionId: execution, ControlId: turn, OperationId: operation}
			if got := receiptForOperation(nil, manager, query, settle).GetCopy(); got != protocol.EnvOperationReceipt_UNKNOWN {
				t.Fatalf("pre-handler receipt = %s; want UNKNOWN", got)
			}
			if status, started := manager.BeginCopy(execution, turn, operation); status != temp.CopyPending || !started {
				t.Fatalf("handler could not consume admission marker: %s, %t", status, started)
			}
		})
	}
}

// Checks an installed grant still admits OPEN but cannot start work after absence is settled.
func TestSettledAbsenceWithInstalledGrant(t *testing.T) {
	clock := newGrantTestClock(time.Now())
	subject := grantTestKey(t)
	connection, peer, events, cancel := grantTestConnection(t, clock, subject)
	defer cancel()
	defer peer.Close()

	execution, turn := nextNumericTestID(), nextNumericTestID()
	copyOperation, execOperation := nextNumericTestID(), nextNumericTestID()
	copyKey := &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "file", Reference: decimalReference(copyOperation)}
	execGrantKey := &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "exec", Reference: decimalReference(execOperation)}
	scope, err := proto.Marshal(&protocol.ExecStreamGrant{ExecutionId: execution, ControlId: turn})
	if err != nil {
		t.Fatal(err)
	}
	connectionGrantUpdate(t, connection, 2, []*protocol.Grant{{Key: copyKey}, {Key: execGrantKey, Params: scope}}, nil)

	exec := NewExecTarget(nil)
	manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	copyQuery := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, SourceExecutionId: execution, ControlId: turn, OperationId: copyOperation}
	execQuery := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_EXEC, SourceExecutionId: execution, ControlId: turn, OperationId: execOperation}
	if got := receiptForOperation(exec, manager, copyQuery, true).GetCopy(); got != protocol.EnvOperationReceipt_NOT_STARTED {
		t.Fatalf("settled copy receipt = %s; want NOT_STARTED", got)
	}
	if got := receiptForOperation(exec, manager, execQuery, true).GetExec().GetState(); got != protocol.ExecOutcome_NOT_STARTED {
		t.Fatalf("settled exec receipt = %s; want NOT_STARTED", got)
	}
	if _, err := grantTestOpen(t, peer, "file", decimalReference(copyOperation), 0, nil); err != nil {
		t.Fatalf("installed file grant refused OPEN: %v", err)
	}
	assertPeerStreamEvent(t, events, "file", decimalReference(copyOperation))
	if !manager.MarkCopyAdmitted(execution, turn, copyOperation) {
		t.Fatal("active file grant admission was refused")
	}
	if status, started := manager.BeginCopy(execution, turn, copyOperation); started || status != temp.CopyNotStarted {
		t.Fatalf("BeginCopy after active grant OPEN = %s, %t; want NOT_STARTED, false", status, started)
	}
	if _, err := grantTestOpen(t, peer, "exec", decimalReference(execOperation), 0, nil); err != nil {
		t.Fatalf("installed exec grant refused OPEN: %v", err)
	}
	assertPeerStreamEvent(t, events, "exec", decimalReference(execOperation))
	if !exec.RecordPeerAdmission(decimalReference(execOperation), scope) {
		t.Fatal("active exec grant admission was refused")
	}
	if admitted, _ := exec.reserve(execKey{execution, turn, execOperation}, time.Now()); admitted {
		t.Fatal("reserve admitted exec after settled absence and active grant OPEN")
	}
}
