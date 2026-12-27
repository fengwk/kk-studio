package localagent

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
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
	id := uuid.New()
	// Reuse a persisted metadata fixture, then make the event destination unwritable.
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: "66666666-6666-4666-8666-666666666666", ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
	s.records[id] = r
	if !s.save(id, r) {
		t.Fatal(s.failed)
	}
	if err = os.Mkdir(filepath.Join(s.dir, id+".events.00000000000000000000"), 0700); err != nil {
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
	id := uuid.New()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: "66666666-6666-4666-8666-666666666666", ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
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
	id := uuid.New()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: uuid.New(), ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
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

func TestCrashAfterEachJournalWriteStep(t *testing.T) {
	for _, stage := range []string{"event-created", "event-appended", "event-synced", "event-closed", "metadata-published", "segments-removed"} {
		t.Run(stage, func(t *testing.T) {
			dir := t.TempDir()
			s, err := NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			id, execution := uuid.New(), uuid.New()
			r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: "66666666-6666-4666-8666-666666666666", ExecutionId: execution}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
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
