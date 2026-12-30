package localagent

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const dependencyTestDeployment = "00000000-0000-4000-8000-000000000001"

func openDependencyReceipt(t *testing.T, manager *temp.Manager, id string) temp.Receipt {
	t.Helper()
	file, receipt, release, err := manager.OpenRead(id)
	if err != nil {
		t.Fatal(err)
	}
	if err := file.Close(); err != nil {
		t.Fatal(err)
	}
	release()
	return receipt
}

func publishDependency(t *testing.T, manager *temp.Manager, cwd, filename string) *p.LocalTempReference {
	t.Helper()
	content := []byte("attachment")
	writer, err := manager.Reserve(cwd, filename, int64(len(content)))
	if err != nil {
		t.Fatal(err)
	}
	defer writer.Close()
	if _, err := writer.Write(content); err != nil {
		t.Fatal(err)
	}
	r, err := writer.Publish(int64(len(content)), sha256.Sum256(content))
	if err != nil {
		t.Fatal(err)
	}
	return &p.LocalTempReference{EntryId: r.EntryID, Filename: filename}
}

func dependencyManager(t *testing.T, data string) *temp.Manager {
	t.Helper()
	manager, err := temp.Open(data, dependencyTestDeployment, 101)
	if err != nil {
		t.Fatal(err)
	}
	return manager
}

type dependencyRuntime struct {
	t          *testing.T
	ctx        context.Context
	supervisor *fakeSupervisor
	service    *Service
	route      Route
}

type dependencyTurn struct {
	*dependencyRuntime
	start  *p.LocalTurnControl
	bridge *fakeBridge
	reader *json.Decoder
	plan   Plan
	stream *Subscription
	epoch  string
	close  func()
}

func newDependencyRuntime(t *testing.T, manager *temp.Manager) *dependencyRuntime {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	supervisor := new(fakeSupervisor)
	cwd := t.TempDir()
	host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		cancel()
		t.Fatal(err)
	}
	s, err := NewService(ctx, host, filepath.Join(t.TempDir(), "journal"), "127.0.0.1:1", new(executionipc.Registry), manager, func() int { return 4 })
	if err != nil {
		cancel()
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait(); cancel() })
	return &dependencyRuntime{t, ctx, supervisor, s, Route{uuid.New(), uuid.New()}}
}

func (r *dependencyRuntime) run(cwd string, refs []*p.LocalTempReference, handoff string, steer bool) *dependencyTurn {
	r.t.Helper()
	bridge := newFakeBridge(r.t)
	closeBridge := sync.OnceFunc(func() { _ = bridge.toHost.Close(); _ = bridge.fromHost.Close(); close(bridge.exited) })
	stop := context.AfterFunc(r.ctx, closeBridge)
	r.t.Cleanup(func() { stop(); closeBridge() })
	r.supervisor.process = bridge
	start := startRequest(nextTestID(), cwd, r.route, time.Now(), false)
	start.GetStart().Plan.TempEntries = refs
	start.GetStart().Plan.HandoffFile = handoff
	if got := r.service.Control(r.ctx, r.route, start, true); got.State != accepted {
		r.t.Fatalf("START: %v", got)
	}
	reader := json.NewDecoder(bridge.fromHost)
	var cmd command
	if err := reader.Decode(&cmd); err != nil || cmd.Type != "start" {
		r.t.Fatalf("host START = %+v, %v", cmd, err)
	}
	var plan Plan
	if err := json.Unmarshal(cmd.Plan, &plan); err != nil || plan.Cwd != cwd {
		r.t.Fatalf("native plan cwd = %q, want %q: %v", plan.Cwd, cwd, err)
	}
	writeFrame(r.t, bridge.toHost, Event{Type: "session", StreamEpoch: cmd.StreamEpoch, Seq: 1, NativeSessionID: "saved", Capabilities: Capabilities{Answer: true, Steer: steer}})
	// The event has reached the service journal only when its stream is readable.
	open := &p.AgentTurnOpen{RunId: start.GetRunId(), ExecutionId: start.GetStart().Authorization.ExecutionId, StreamEpoch: cmd.StreamEpoch}
	var stream *Subscription
	for stream == nil {
		stream, _ = r.service.Subscribe(open)
		if stream == nil {
			select {
			case <-r.ctx.Done():
				r.t.Fatal(r.ctx.Err())
			case <-time.After(time.Millisecond):
			}
		}
	}
	if _, err := stream.Next(r.ctx, 0); err != nil {
		r.t.Fatal(err)
	}
	return &dependencyTurn{r, start, bridge, reader, plan, stream, cmd.StreamEpoch, closeBridge}
}

func (tr *dependencyTurn) receipt(action string, q *p.LocalTurnControl, kind string) (*p.LocalTurnResult, command) {
	tr.t.Helper()
	response := make(chan *p.LocalTurnResult, 1)
	go func() { response <- tr.service.Control(tr.ctx, tr.route, q, true) }()
	var cmd command
	if err := tr.reader.Decode(&cmd); err != nil || cmd.Type != action {
		tr.t.Fatalf("bridge command = %+v, want %s: %v", cmd, action, err)
	}
	frame := map[string]any{"type": "result", "id": cmd.ID}
	if kind != "" {
		frame["outcome"] = ControlResult{Kind: kind}
	}
	writeFrame(tr.t, tr.bridge.toHost, frame)
	select {
	case got := <-response:
		return got, cmd
	case <-tr.ctx.Done():
		tr.t.Fatal(tr.ctx.Err())
		return nil, cmd
	}
}

func (tr *dependencyTurn) steer(refs ...*p.LocalTempReference) *p.LocalTurnControl {
	return &p.LocalTurnControl{RunId: proto.Int64(tr.start.GetRunId()), RequestId: "steer", Action: &p.LocalTurnControl_Steer{Steer: &p.LocalTurnSteer{ExecutionId: tr.start.GetStart().Authorization.ExecutionId, Input: "continue", TempEntries: refs}}}
}

func readTestRecord(t *testing.T, filename string) *journalRecord {
	t.Helper()
	body, err := os.ReadFile(filename)
	if err != nil {
		t.Fatal(err)
	}
	var r journalRecord
	if err := json.Unmarshal(body, &r); err != nil {
		t.Fatal(err)
	}
	if r.Format == 1 {
		runID, err := id.Parse(strings.TrimSuffix(filepath.Base(filename), ".json"))
		if err != nil {
			t.Fatal(err)
		}
		if err := r.loadEvents(filepath.Dir(filename), runID); err != nil {
			t.Fatal(err)
		}
	}
	return &r
}

func (r *dependencyRuntime) checkpoint() string {
	r.t.Helper()
	dir := filepath.Join(r.t.TempDir(), "restart")
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		r.t.Fatal(err)
	}
	files, err := os.ReadDir(r.service.dir)
	if err != nil {
		r.t.Fatal(err)
	}
	for _, f := range files {
		body, err := os.ReadFile(filepath.Join(r.service.dir, f.Name()))
		if err != nil {
			r.t.Fatal(err)
		}
		if err := native.WritePrivateFile(filepath.Join(dir, f.Name()), body); err != nil {
			r.t.Fatal(err)
		}
	}
	return dir
}

func reopenDependencyService(t *testing.T, manager *temp.Manager, journal string) (*Service, error) {
	t.Helper()
	s, err := NewService(t.Context(), nil, journal, "127.0.0.1:1", new(executionipc.Registry), manager, func() int { return 4 })
	if err == nil {
		t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	}
	return s, err
}

func checkQuota(t *testing.T, manager *temp.Manager, cwd string, held bool) {
	t.Helper()
	// This is a logical reservation only; it never writes a multi-GiB file.
	writer, err := manager.Reserve(cwd, "quota-pressure", temp.Quota)
	if writer != nil {
		defer writer.Close()
	}
	if held && !errors.Is(err, temp.ErrQuota) || !held && err != nil {
		t.Fatalf("full quota reservation with held=%v: %v", held, err)
	}
}

func TestTempRecoveryUsesManifestIdentity(t *testing.T) {
	for _, loss := range []string{"deleted-file", "moved-workspace", "missing-manifest"} {
		t.Run(loss, func(t *testing.T) {
			data, cwd, otherCwd := t.TempDir(), t.TempDir(), t.TempDir()
			manager := dependencyManager(t, data)
			entry := publishDependency(t, manager, cwd, "dependency.md")
			valid := publishDependency(t, manager, otherCwd, "valid.md")
			runtime := newDependencyRuntime(t, manager)
			first := runtime.run(cwd, []*p.LocalTempReference{entry}, "", true)
			second := runtime.run(otherCwd, []*p.LocalTempReference{valid}, "", true)
			journal := runtime.checkpoint() // durable image before either scope exits
			before := readTestRecord(t, filepath.Join(journal, filepath.Base(runtime.service.file(first.start.GetRunId()))))
			if len(before.HeldTempEntries) != 1 || before.HeldTempEntries[0].EntryID != entry.EntryId {
				t.Fatalf("missing START hold in durable image: %+v", before.HeldTempEntries)
			}
			published := openDependencyReceipt(t, manager, entry.EntryId)
			switch loss {
			case "deleted-file":
				if err := os.Remove(filepath.Join(cwd, published.RelativePath)); err != nil {
					t.Fatal(err)
				}
			case "moved-workspace":
				if err := os.Rename(cwd, cwd+"-moved"); err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = os.Rename(cwd+"-moved", cwd) })
			case "missing-manifest":
				if err := os.Remove(filepath.Join(data, "temp-manifest", entry.EntryId+".json")); err != nil {
					t.Fatal(err)
				}
			}
			manager = dependencyManager(t, data)
			var warnings bytes.Buffer
			previous := slog.Default()
			slog.SetDefault(slog.New(slog.NewTextHandler(&warnings, nil)))
			recovered, err := reopenDependencyService(t, manager, journal)
			slog.SetDefault(previous)
			if err != nil {
				t.Fatal(err)
			}
			keys := readTestRecord(t, recovered.file(first.start.GetRunId())).HeldTempEntries
			if loss == "missing-manifest" {
				if len(keys) != 0 || !strings.Contains(warnings.String(), entry.EntryId) {
					t.Fatalf("missing manifest key persisted or not logged: %+v %s", keys, warnings.String())
				}
			} else if len(keys) != 1 || warnings.Len() != 0 {
				t.Fatalf("host path loss changed manifest-based pins: %+v %s", keys, warnings.String())
			}
			if got := readTestRecord(t, recovered.file(second.start.GetRunId())).HeldTempEntries; len(got) != 1 || got[0].EntryID != valid.EntryId {
				t.Fatalf("other execution hold lost: %+v", got)
			}
			checkQuota(t, manager, otherCwd, true)
			for _, tr := range []*dependencyTurn{first, second} {
				got := recovered.Control(t.Context(), runtime.route, tr.start, true)
				if got.State != logicalEnd || got.Terminal == nil || got.Exit != nil || got.NoStartEvidence != 0 || got.LastCursor != 2 {
					t.Fatalf("restart changed execution evidence or reissued START: %v", got)
				}
			}
		})
	}
}

func TestSteerJournalsOnlyRetainedTempHolds(t *testing.T) {
	for _, tc := range []struct {
		kind, code string
		kept       bool
	}{
		{"accepted", "", true}, {"rejected", "", false}, {"unsupported", "", false},
		{"no-capability", "UNSUPPORTED_CAPABILITY", false},
		{"unknown", "DELIVERY_UNKNOWN", true}, {"future-kind", "DELIVERY_UNKNOWN", true}, {"", "DELIVERY_UNKNOWN", true},
	} {
		t.Run(tc.kind, func(t *testing.T) {
			data, cwd := t.TempDir(), t.TempDir()
			manager := dependencyManager(t, data)
			entry := publishDependency(t, manager, cwd, "steer.md")
			runtime := newDependencyRuntime(t, manager)
			tr := runtime.run(cwd, nil, "", tc.kind != "no-capability")
			q := tr.steer(entry, &p.LocalTempReference{EntryId: uuid.New(), Filename: "missing.md"})
			var got *p.LocalTurnResult
			if tc.kind == "no-capability" {
				got = tr.service.Control(tr.ctx, tr.route, q, true)
			} else {
				var cmd command
				got, cmd = tr.receipt("steer", q, tc.kind)
				if !strings.Contains(cmd.Input, `"missing.md" [unavailable]`) {
					t.Fatalf("unavailable attachment not rendered: %s", cmd.Input)
				}
			}
			if got.ErrorCode != tc.code || got.Exit != nil || got.Terminal != nil {
				t.Fatalf("STEER result = %v, want %q with an active turn", got, tc.code)
			}
			req := readTestRecord(t, tr.service.file(q.GetRunId())).Requests[q.RequestId]
			if tc.kept && (len(req.HeldTempEntries) != 1 || req.HeldTempEntries[0].EntryID != entry.EntryId) || !tc.kept && len(req.HeldTempEntries) != 0 {
				t.Fatalf("unexpected durable STEER holds: %+v", req.HeldTempEntries)
			}
			checkQuota(t, manager, cwd, tc.kept)
			if tc.kind == "accepted" {
				// Confirmed scope exit clears the journal pin, without clearing the receipt.
				tr.close()
				for cursor := uint64(1); ; cursor++ {
					if _, err := tr.stream.Next(tr.ctx, cursor); err != nil {
						if !errors.Is(err, io.EOF) {
							t.Fatal(err)
						}
						break
					}
				}
				final := readTestRecord(t, tr.service.file(q.GetRunId()))
				if !final.Exit.GetConfirmed() || final.hasHolds() {
					t.Fatalf("confirmed exit left durable holds: %+v", final)
				}
				checkQuota(t, manager, cwd, false)
			}
			recovered, err := reopenDependencyService(t, dependencyManager(t, data), runtime.checkpoint())
			if err != nil {
				t.Fatal(err)
			}
			query := proto.CloneOf(q)
			query.ReceiptOnly = true
			if replay := recovered.Control(t.Context(), tr.route, query, false); replay.ErrorCode != got.ErrorCode || replay.ControlReceiptJson != got.ControlReceiptJson {
				t.Fatalf("STEER receipt changed across restart: original=%v replay=%v", got, replay)
			}
		})
	}
}

// A crash after the bridge received STEER but before sending its receipt must
// recover the dispatch intent without resending the prompt or losing its pin.
func TestRestartKeepsInFlightSteerHoldAndReceipt(t *testing.T) {
	data, cwd := t.TempDir(), t.TempDir()
	manager := dependencyManager(t, data)
	entry := publishDependency(t, manager, cwd, "in-flight.md")
	runtime := newDependencyRuntime(t, manager)
	tr := runtime.run(cwd, nil, "", true)
	q := tr.steer(entry, &p.LocalTempReference{EntryId: uuid.New(), Filename: "unavailable.md"})
	response := make(chan *p.LocalTurnResult, 1)
	go func() { response <- tr.service.Control(tr.ctx, tr.route, q, true) }()
	var cmd command
	if err := tr.reader.Decode(&cmd); err != nil || cmd.Type != "steer" {
		t.Fatalf("in-flight STEER = %+v, %v", cmd, err)
	}
	// Reopen an image taken before the bridge has returned any result.
	manager = dependencyManager(t, data)
	recovered, err := reopenDependencyService(t, manager, runtime.checkpoint())
	if err != nil {
		t.Fatal(err)
	}
	if replay := recovered.Control(t.Context(), tr.route, q, true); replay.ErrorCode != "DELIVERY_UNKNOWN" || replay.Exit != nil {
		t.Fatalf("in-flight STEER replay: %v", replay)
	}
	checkQuota(t, manager, cwd, true)
	tr.close()
	select {
	case got := <-response:
		if got.ErrorCode != "DELIVERY_UNKNOWN" {
			t.Fatalf("bridge exit without a receipt: %v", got)
		}
	case <-tr.ctx.Done():
		t.Fatal(tr.ctx.Err())
	}
}

func TestSymlinkWorkspaceForStartSteerAndHandoff(t *testing.T) {
	parent := t.TempDir()
	actual := filepath.Join(parent, "private", "tmp")
	if err := os.MkdirAll(actual, 0700); err != nil {
		t.Fatal(err)
	}
	actual, err := filepath.EvalSymlinks(actual)
	if err != nil {
		t.Fatal(err)
	}
	logical := filepath.Join(parent, "tmp")
	if err := os.Symlink(actual, logical); err != nil {
		t.Skipf("symlink unavailable: %v", err)
	}
	manager := dependencyManager(t, t.TempDir())
	entry := publishDependency(t, manager, logical, "linked.md")
	history := publishDependency(t, manager, logical, "history.md")
	historyReceipt := openDependencyReceipt(t, manager, history.EntryId)
	entryReceipt := openDependencyReceipt(t, manager, entry.EntryId)
	if _, err := manager.AcquireExecutionInput(t.TempDir(), entry.EntryId, entry.Filename); err == nil {
		t.Fatal("attachment crossed the manifest workspace boundary")
	}
	if _, err := manager.AcquireExecutionInput(logical, entry.EntryId, history.Filename); err == nil {
		t.Fatal("mismatched attachment filename was accepted")
	}
	if _, err := manager.AcquireHandoff(t.TempDir(), filepath.Join(actual, historyReceipt.RelativePath)); err == nil {
		t.Fatal("handoff crossed the manifest workspace boundary")
	}
	runtime := newDependencyRuntime(t, manager)
	for _, base := range []string{logical, actual} {
		tr := runtime.run(logical, []*p.LocalTempReference{entry}, filepath.Join(base, historyReceipt.RelativePath), true)
		attachment := strconv.Quote(filepath.Join(actual, entryReceipt.RelativePath))
		if !strings.Contains(tr.plan.Input, attachment) || !strings.Contains(tr.plan.FreshSessionPrefix, strconv.Quote(filepath.Join(actual, historyReceipt.RelativePath))) || tr.plan.Cwd != logical {
			t.Fatalf("START attachment paths or native session directory incorrect: %+v", tr.plan)
		}
		if got, cmd := tr.receipt("steer", tr.steer(entry), "accepted"); got.ErrorCode != "" || !strings.Contains(cmd.Input, attachment) {
			t.Fatalf("symlink STEER: %v / %s", got, cmd.Input)
		}
	}
}

func TestUnavailableHandoffRejectsDirectButNotResume(t *testing.T) {
	cwd := t.TempDir()
	runtime := newDependencyRuntime(t, dependencyManager(t, t.TempDir()))
	q := startRequest(nextTestID(), cwd, runtime.route, time.Now(), false)
	q.GetStart().Plan.HandoffFile = filepath.Join(cwd, ".kk-studio", "temp", dependencyTestDeployment, "101", uuid.New(), "history.md")
	got := runtime.service.Control(runtime.ctx, runtime.route, q, true)
	if got.State != notStarted || got.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION || got.ErrorCode != "HANDOFF_UNAVAILABLE" || got.Exit != nil {
		t.Fatalf("missing required handoff: %v", got)
	}
	if r := readTestRecord(t, runtime.service.file(q.GetRunId())); r.hasHolds() || r.NoStartEvidence != got.NoStartEvidence {
		t.Fatalf("unexpected durable rejection: %+v", r)
	}
	plan := proto.CloneOf(q.GetStart().Plan)
	plan.NativeSessionId, plan.FreshSessionPrefix = "old-session", "fallback"
	resume, held, err := runtime.service.resolvePlanInputs(plan)
	if err != nil || len(held) != 0 || resume.FreshSessionPrefix != "" || resume.Input != plan.Input {
		t.Fatalf("missing optional handoff should disable fallback only: %+v / %v", resume, err)
	}
}

func TestUnknownAnswerAndAbortRetainUncertainty(t *testing.T) {
	for _, kind := range []string{"unknown", "future-kind"} {
		t.Run(kind, func(t *testing.T) {
			runtime := newDependencyRuntime(t, nil)
			tr := runtime.run(t.TempDir(), nil, "", true)
			writeFrame(t, tr.bridge.toHost, Event{Type: "question", StreamEpoch: tr.epoch, Seq: 2, RequestID: "question-1"})
			if _, err := tr.stream.Next(tr.ctx, 1); err != nil {
				t.Fatal(err)
			}
			answer := &p.LocalTurnControl{RunId: proto.Int64(tr.start.GetRunId()), RequestId: "answer", Action: &p.LocalTurnControl_Answer{Answer: &p.LocalTurnAnswer{ExecutionId: tr.start.GetStart().Authorization.ExecutionId, QuestionId: "question-1", AnswerJson: `{"kind":"answered"}`}}}
			if got, _ := tr.receipt("answer", answer, "rejected"); got.ErrorCode != "" {
				t.Fatalf("first answer should be definitively rejected: %v", got)
			}
			answer.RequestId = "second-answer"
			if got, _ := tr.receipt("answer", answer, kind); got.ErrorCode != "DELIVERY_UNKNOWN" || got.ControlReceiptJson != "" {
				t.Fatalf("unknown answer: %v", got)
			}
			if got := runtime.service.Control(tr.ctx, tr.route, answer, true); got.ErrorCode != "DELIVERY_UNKNOWN" {
				t.Fatalf("same answer must replay uncertainty: %v", got)
			}
			answer.RequestId = "third-answer"
			if got := runtime.service.Control(tr.ctx, tr.route, answer, true); got.ErrorCode != "ANSWER_ALREADY_SUBMITTED" {
				t.Fatalf("unknown answer released the question: %v", got)
			}
			abort := &p.LocalTurnControl{RunId: proto.Int64(tr.start.GetRunId()), RequestId: "abort", Action: &p.LocalTurnControl_Abort{Abort: &p.LocalTurnAbort{ExecutionId: tr.start.GetStart().Authorization.ExecutionId}}}
			if got, _ := tr.receipt("abort", abort, kind); got.ErrorCode != "DELIVERY_UNKNOWN" || got.ControlReceiptJson != "" {
				t.Fatalf("unknown abort: %v", got)
			}
			if got := runtime.service.Control(tr.ctx, tr.route, abort, true); got.ErrorCode != "DELIVERY_UNKNOWN" {
				t.Fatalf("same abort must replay uncertainty: %v", got)
			}
		})
	}
}

func TestLocalJournalRejectsUnknownFields(t *testing.T) {
	runtime := newDependencyRuntime(t, nil)
	tr := runtime.run(t.TempDir(), nil, "", true)
	dir := runtime.checkpoint()
	file := filepath.Join(dir, filepath.Base(tr.service.file(tr.start.GetRunId())))
	body, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	body = bytes.TrimSpace(body)
	body = append(body[:len(body)-1], []byte(`,"Unexpected":true}`)...)
	if err := native.WritePrivateFile(file, body); err != nil {
		t.Fatal(err)
	}
	if _, err := reopenDependencyService(t, nil, dir); err == nil || !strings.Contains(err.Error(), file) || !strings.Contains(err.Error(), `unknown field "Unexpected"`) {
		t.Fatalf("journal with an unknown field accepted or not identified: %v", err)
	}
}
