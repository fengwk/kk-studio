package runtime

import "testing"

// Asserts terminal transitions, state mapping, and independent exit evidence.
func TestJournalTerminalStateAndExitEvidenceEdges(t *testing.T) {
	if _, err := NewInvocationJournal(0); err == nil {
		t.Fatal("journal accepted zero retention capacity")
	}
	journal, err := NewInvocationJournal(3)
	if err != nil {
		t.Fatal(err)
	}
	if completeJournalForTest(t, journal, "missing", InvocationFailed, []byte("failed")) {
		t.Fatal("unknown invocation was completed")
	}
	for _, terminal := range []struct {
		state InvocationState
		want  InvocationState
	}{
		{InvocationCompleted, InvocationCompleted},
		{InvocationFailed, InvocationFailed},
		{InvocationCancelled, InvocationCancelled},
	} {
		started := journal.Start(string(terminal.state), "echo")
		if !started.Created {
			t.Fatalf("start %q failed", terminal.state)
		}
		if completeJournalForTest(t, journal, string(terminal.state), InvocationRunning, []byte("not terminal")) {
			t.Fatalf("RUNNING state completed as terminal for %q", terminal.state)
		}
		if !completeJournalForTest(t, journal, string(terminal.state), terminal.state, []byte(string(terminal.state))) {
			t.Fatalf("terminal transition %q failed", terminal.state)
		}
		if completeJournalForTest(t, journal, string(terminal.state), InvocationFailed, []byte("replacement")) {
			t.Fatalf("terminal state %q was replaced", terminal.state)
		}
		entry, ok := journal.Get(string(terminal.state))
		if !ok || entry.State != terminal.want || string(entry.Terminal) != string(terminal.state) {
			t.Fatalf("terminal mapping for %q = %+v, present=%t", terminal.state, entry, ok)
		}
	}
	if confirmExitForTest(t, journal, "unknown") {
		t.Fatal("exit was confirmed for unknown invocation")
	}
	if !confirmExitForTest(t, journal, string(InvocationCompleted)) {
		t.Fatal("exit confirmation did not apply to a terminal invocation")
	}
	entry, ok := journal.Get(string(InvocationCompleted))
	if !ok || !entry.Exited || entry.State != InvocationCompleted {
		t.Fatalf("exit confirmation changed terminal state: %+v", entry)
	}
	if confirmExitForTest(t, journal, string(InvocationCompleted)) {
		t.Fatal("duplicate exit confirmation succeeded")
	}
}
