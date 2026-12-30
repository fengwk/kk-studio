package localagent

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"

	"google.golang.org/protobuf/proto"
)

func TestEventWriteFailureClosesDelivery(t *testing.T) {
	s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id := nextTestID()
	// Reuse a persisted metadata fixture, then make the event destination unwritable.
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
	s.records[id] = r
	if !s.save(id, r) {
		t.Fatal(s.failed)
	}
	if err = os.Mkdir(eventPath(s.dir, id, 1), 0700); err != nil {
		t.Fatal(err)
	}
	s.observe(id, r, Event{Type: "text", StreamEpoch: "epoch", Raw: json.RawMessage(`{"type":"text","text":"body"}`)})
	if s.failed == nil {
		t.Fatal("disk failure was ignored")
	}
	if _, err = s.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: r.Authorization.ExecutionId, StreamEpoch: "epoch"}); err == nil {
		t.Fatal("uncertain journal delivered")
	}
}

func TestOversizedTerminalCannotExhaustMetadata(t *testing.T) {
	s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id := nextTestID()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
	s.records[id] = r
	raw, _ := json.Marshal(map[string]any{"type": "ended", "streamEpoch": "epoch", "seq": 1, "outcome": map[string]string{"kind": "failed", "message": strings.Repeat("x", 5<<20)}})
	s.observe(id, r, Event{Type: "ended", StreamEpoch: "epoch", Raw: raw})
	if s.failed != nil || r.Terminal == nil {
		t.Fatalf("terminal invalidated journal: %v", s.failed)
	}
	metadata, err := os.ReadFile(s.file(id))
	if err != nil {
		t.Fatal(err)
	}
	if len(metadata) > 16<<10 {
		t.Fatalf("metadata retained event body: %d", len(metadata))
	}
}

// An unpublished frame appended to the retained last segment must be
// truncated even when ACK already moved the floor to that same cursor.
func TestRestartTruncatesUnpublishedTailAfterFullyAcknowledgedSave(t *testing.T) {
	dir := t.TempDir()
	s, err := NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	id := nextTestID()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
	s.mu.Lock()
	s.records[id] = r
	s.mu.Unlock()
	text := func() {
		s.observe(id, r, Event{Type: "text", StreamEpoch: "epoch", Raw: json.RawMessage(`{"type":"text"}`)})
	}
	text()
	sub, err := s.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: r.Authorization.ExecutionId, StreamEpoch: "epoch"})
	if err != nil {
		t.Fatal(err)
	}
	if err := sub.Ack(&p.AgentTurnAck{RunId: id, StreamEpoch: "epoch", CommittedCursor: 1}, 1); err != nil {
		t.Fatal(err)
	}
	s.mu.Lock()
	if !s.save(id, r) {
		s.mu.Unlock()
		t.Fatal(s.failed)
	}
	s.mu.Unlock()
	s.journalCheckpoint = func(stage string) error {
		if stage == "event-closed" {
			return errors.New("crash")
		}
		return nil
	}
	text()
	s.StopAdmission()
	s.Wait()
	for restart := range 2 {
		s, err = NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
		if err != nil {
			t.Fatal(err)
		}
		s.mu.Lock()
		r = s.records[id]
		s.mu.Unlock()
		s.StopAdmission()
		s.Wait()
		var event p.AgentTurnEvent
		if len(r.Events) == 0 || proto.Unmarshal(r.Events[len(r.Events)-1], &event) != nil || event.GetTerminal() == nil {
			t.Fatalf("restart %d: last frame is not terminal: floor=%d last=%d %v", restart+1, r.Floor, r.Last, &event)
		}
	}
}

func TestRestartAfterEarlySegmentTruncationDoesNotReplayUnpublishedTail(t *testing.T) {
	dir := t.TempDir()
	openService := func() *Service {
		t.Helper()
		s, err := NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { s.StopAdmission(); s.Wait() })
		return s
	}
	s := openService()
	id, execution := nextTestID(), nextTestID()
	route := Route{uuid.New(), uuid.New()}
	auth := &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution, DaemonInstanceId: route.Instance, RouteGeneration: route.Generation, IssuedAtMillis: time.Now().UnixMilli()}
	const epoch = "epoch"
	const last = eventSegmentFrames + 1 // the final segment still has room for the restart's terminal
	const receipt = `{"kind":"accepted"}`
	steer := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "steer:1", ReceiptOnly: true, Action: &p.LocalTurnControl_Steer{Steer: &p.LocalTurnSteer{ExecutionId: execution, Input: "fixture"}}}
	r := &journalRecord{Authorization: auth, State: accepted, Epoch: epoch, Requests: map[string]requestReceipt{steer.RequestId: {Digest: interactionDigest(steer), Result: receipt}}, Expires: time.Now().Add(time.Hour)}
	s.records[id] = r
	s.observe(id, r, Event{Type: "session", StreamEpoch: epoch, Seq: 1, NativeSessionID: "session"})
	open := &p.AgentTurnOpen{RunId: id, ExecutionId: execution, StreamEpoch: epoch}
	stream, err := s.Subscribe(open)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := stream.Next(t.Context(), 0); err != nil {
		t.Fatal(err)
	}
	if err = stream.Ack(&p.AgentTurnAck{RunId: id, StreamEpoch: epoch, CommittedCursor: 1}, 1); err != nil {
		t.Fatal(err)
	}
	for seq := uint64(2); seq <= last; seq++ {
		raw := json.RawMessage(fmt.Sprintf(`{"type":"text","streamEpoch":%q,"seq":%d,"step":1,"text":"fixture"}`, epoch, seq))
		s.observe(id, r, Event{Type: "text", StreamEpoch: epoch, Seq: seq, Raw: raw})
	}
	if s.failed != nil || r.Last != last {
		t.Fatalf("could not persist the promised range: last=%d, err=%v", r.Last, s.failed)
	}
	crash := errors.New("interrupted before publishing the tail")
	s.journalCheckpoint = func(stage string) error {
		if stage == "event-closed" {
			return crash
		}
		return nil
	}
	const question = `{"questions":[{"id":"q","question":"Continue?","header":"Choice","allowOther":false,"multiSelect":false,"secret":false,"options":[{"label":"Yes","description":"Continue"}]}]}`
	raw := json.RawMessage(fmt.Sprintf(`{"type":"question","streamEpoch":%q,"seq":%d,"requestId":"unpublished-question","question":%s}`, epoch, last+1, question))
	s.observe(id, r, Event{Type: "question", StreamEpoch: epoch, Seq: last + 1, RequestID: "unpublished-question", Raw: raw})
	if !errors.Is(s.failed, crash) {
		t.Fatalf("unpublished tail not staged: %v", s.failed)
	}
	s.StopAdmission()
	s.Wait()
	path := eventPath(dir, id, 1)
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(path, info.Size()-1); err != nil {
		t.Fatal(err)
	}

	attach := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "attach", Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: auth, StreamEpoch: epoch, CommittedCursor: 1}}}
	open.CommittedCursor = last
	for restart := 1; restart <= 2; restart++ {
		recovered := openService()
		got := recovered.Control(t.Context(), route, attach, false)
		if got.ErrorCode != "" || got.History != trimmed || got.AckedCursor != 1 || got.LastCursor != last+1 || got.State != logicalEnd || got.QuestionId != "" || got.Exit != nil || !strings.Contains(got.Terminal.GetEventJson(), "runtime_exited") {
			t.Fatalf("restart %d: incorrect gap or recovery facts: %v", restart, got)
		}
		if replay := recovered.Control(t.Context(), route, steer, false); replay.ErrorCode != "" || replay.ControlReceiptJson != receipt {
			t.Fatalf("restart %d: durable receipt changed: %v", restart, replay)
		}
		beforeFloor := proto.CloneOf(open)
		beforeFloor.CommittedCursor = last - 1
		if _, err := recovered.Subscribe(beforeFloor); !errors.Is(err, ErrJournalGap) {
			t.Fatalf("restart %d: stream crossed a missing cursor: %v", restart, err)
		}
		stream, err := recovered.Subscribe(open)
		if err != nil {
			t.Fatal(err)
		}
		data, err := stream.Next(t.Context(), last)
		if err != nil {
			t.Fatal(err)
		}
		var frame p.AgentTurnEvent
		if err := proto.Unmarshal(data, &frame); err != nil || frame.Cursor != last+1 || !proto.Equal(frame.GetTerminal(), got.Terminal) {
			t.Fatalf("restart %d: replay is not the recorded terminal: %v, %v", restart, &frame, err)
		}
		if _, err := stream.Next(t.Context(), last+1); !errors.Is(err, io.EOF) {
			t.Fatalf("restart %d: unexpected frame after terminal: %v", restart, err)
		}
		recovered.StopAdmission()
		recovered.Wait()
	}
}

func TestCrashAfterEachJournalWriteStep(t *testing.T) {
	for _, stage := range []string{"event-created", "event-appended", "event-synced", "event-closed", "metadata-published", "segments-removed"} {
		t.Run(stage, func(t *testing.T) {
			dir := t.TempDir()
			s, err := NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			id, execution := nextTestID(), nextTestID()
			r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
			s.records[id] = r
			if !s.save(id, r) {
				t.Fatal(s.failed)
			}
			hit := false
			s.journalCheckpoint = func(point string) error {
				if point == stage {
					hit = true
					return errors.New("injected crash")
				}
				return nil
			}
			s.observe(id, r, Event{Type: "text", StreamEpoch: "epoch", Raw: json.RawMessage(`{"type":"text","text":"durable"}`)})
			if !hit || s.failed == nil {
				t.Fatal("crash point not reached")
			}
			s.StopAdmission()
			s.Wait()
			restarted, err := NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			defer func() { restarted.StopAdmission(); restarted.Wait() }()
			recovered := restarted.records[id]
			want := uint64(0)
			if stage == "metadata-published" || stage == "segments-removed" {
				want = 1
			}
			// The interrupted run gains exactly one frame: its logical end.
			if recovered.Last != want+1 || recovered.Floor != 0 || uint64(len(recovered.Events)) != want+1 {
				t.Fatalf("crash recovery invented/lost frames: %+v", recovered)
			}
			var event p.AgentTurnEvent
			if err := proto.Unmarshal(recovered.Events[want], &event); err != nil || !strings.Contains(event.GetTerminal().GetEventJson(), "runtime_exited") {
				t.Fatalf("interrupted run has no logical end: %v %v", &event, err)
			}
			if recovered.Exit != nil {
				t.Fatal("crash invented exit evidence")
			}
		})
	}
}
