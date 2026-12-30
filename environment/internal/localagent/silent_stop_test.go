package localagent

import (
	"context"
	"encoding/json"
	"path/filepath"
	"testing"
	"testing/synctest"
	"time"
)

// The bridge keeps stdout open and never replies to stop_job. Only supervisor
// termination can release its scope.
type silentStopBridge struct{ *trackedBridge }

func (b *silentStopBridge) Terminate(ctx context.Context, grace time.Duration) error {
	err := b.trackedBridge.Terminate(ctx, grace)
	if b.terminateCalls.Load() == 1 {
		close(b.exited)
	}
	return err
}

func TestSilentStopJobForcesReleaseAfterLogicalEnd(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		bridge := &silentStopBridge{newTrackedBridge(t)}
		cwd := t.TempDir()
		host, err := New(&routedSupervisor{fallback: bridge}, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
		if err != nil {
			t.Fatal(err)
		}
		plan := Plan{RunID: nextTestID(), Runtime: "codex", Cwd: cwd, Input: "fixture", IPCAddr: "127.0.0.1:1", ExecutionHandle: "fixture"}
		turn, err := host.StartTurn(t.Context(), plan, nil)
		if err != nil {
			t.Fatal(err)
		}
		reader := json.NewDecoder(bridge.fromHost)
		var start, stop command
		if err := reader.Decode(&start); err != nil || start.Type != "start" {
			t.Fatalf("start command: %s, %v", start.Type, err)
		}
		writeFrame(t, bridge.toHost, Event{Type: "session", StreamEpoch: start.StreamEpoch, Seq: 1, NativeSessionID: "1", Capabilities: Capabilities{StopJob: true}})
		result := make(chan error, 1)
		go func() {
			_, err := host.StopJob(t.Context(), plan.RunID, "3")
			result <- err
		}()
		if err := reader.Decode(&stop); err != nil || stop.Type != "stop_job" || stop.JobID != "3" {
			t.Fatalf("stop command: %s/%s, %v", stop.Type, stop.JobID, err)
		}

		// A pending control alone must not start the post-terminal budget.
		const budget = 20 * time.Second
		<-time.After(budget + time.Second)
		if bridge.terminateCalls.Load() != 0 || turn.Snapshot().Terminal != nil {
			t.Fatal("silent control prematurely ended the turn")
		}
		ended := time.Now()
		const outcome = `{"kind":"completed"}`
		writeFrame(t, bridge.toHost, Event{Type: "ended", StreamEpoch: start.StreamEpoch, Seq: 2, Outcome: json.RawMessage(outcome)})
		<-turn.LogicalDone()
		synctest.Wait()
		if len(result) != 0 || turn.Snapshot().Scope != nil {
			t.Fatal("logical end settled the pending control or scope")
		}
		select {
		case <-turn.ExitDone():
		case <-time.After(budget + time.Second):
			t.Fatal("silent bridge was not released")
		}
		if elapsed := time.Since(ended); elapsed != budget || bridge.terminateCalls.Load() != 1 {
			t.Fatalf("termination after %v, calls=%d", elapsed, bridge.terminateCalls.Load())
		}
		state := turn.Snapshot()
		if state.Scope == nil || !state.Scope.Confirmed || state.Scope.Err != nil || string(state.Terminal.Outcome) != outcome {
			t.Fatalf("unexpected terminal or scope: %+v %+v", state.Terminal, state.Scope)
		}
		if err := awaitFakeHostValue(t, result, "stop_job settlement"); err == nil || err.Error() != "bridge exited without a control result" {
			t.Fatalf("unacknowledged stop_job: %v", err)
		}
		if bridge.stdinWriting.Load() != 0 || bridge.stdoutReading.Load() != 0 || bridge.stderrReading.Load() != 0 {
			t.Fatal("bridge I/O still active after scope release")
		}
	})
}
