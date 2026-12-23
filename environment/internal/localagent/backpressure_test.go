package localagent

import (
	"encoding/json"
	"google.golang.org/protobuf/proto"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// The fake clock only advances while the producer waits, so slow disks cannot look like a second wait.
func TestOfflineBackpressureWaitsOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
		if err != nil {
			t.Fatal(err)
		}
		defer func() { s.StopAdmission(); s.Wait() }()
		id := uuid.New()
		r := &localjournal.Record{Authorization: &p.LocalLaunchAuthorization{TurnId: "66666666-6666-4666-8666-666666666666", ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Requests: map[string]localjournal.Receipt{}, Expires: time.Now().Add(journalWindow)}
		s.records[id] = r
		raw := json.RawMessage(`{"type":"text","text":"` + strings.Repeat("x", bodyBudget/2) + `"}`)
		start := time.Now()
		for i := 0; i < 4; i++ {
			s.observe(id, r, Event{Type: "text", StreamEpoch: "epoch", Raw: raw})
		}
		elapsed := time.Since(start)
		if elapsed != bodyBackpressureGrace {
			t.Fatalf("offline producer must wait exactly once, waited %s", elapsed)
		}
		if r.Floor == 0 {
			t.Fatal("offline history was not trimmed")
		}
	})
}

// Every frame is fsynced, which takes milliseconds on some disks; three times the body budget
// already covers sustained ACKs, trimming and recovery. BenchmarkJournalSave measures longer runs.
func TestSustainedFrames(t *testing.T) {
	const frames = uint64(3 * bodyBudget / 1024)
	for _, ack := range []bool{true, false} {
		name := "offline"
		if ack {
			name = "ack"
		}
		t.Run(name, func(t *testing.T) {
			s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			defer func() { s.StopAdmission(); s.Wait() }()
			id, execution := uuid.New(), uuid.New()
			r := &localjournal.Record{Authorization: &p.LocalLaunchAuthorization{TurnId: "66666666-6666-4666-8666-666666666666", ExecutionId: execution}, State: running, Epoch: "epoch", Requests: map[string]localjournal.Receipt{}, Expires: time.Now().Add(journalWindow)}
			s.records[id] = r
			sub, err := s.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: execution, StreamEpoch: "epoch"})
			if err != nil {
				t.Fatal(err)
			}
			raw := json.RawMessage(`{"type":"text","text":"` + strings.Repeat("x", 1024) + `"}`)
			for i := uint64(0); i < frames; i++ {
				s.observe(id, r, Event{Type: "text", StreamEpoch: "epoch", Raw: raw})
				if s.failed != nil {
					t.Fatal(s.failed)
				}
				if ack {
					data, err := sub.Next(t.Context(), i)
					if err != nil {
						t.Fatal(err)
					}
					var frame p.AgentTurnEvent
					if err = proto.Unmarshal(data, &frame); err != nil || frame.Cursor != i+1 {
						t.Fatalf("lost or duplicated cursor %d: %v", i+1, err)
					}
					if err := sub.Ack(&p.AgentTurnAck{RunId: id, StreamEpoch: "epoch", CommittedCursor: i + 1}, i+1); err != nil {
						t.Fatal(err)
					}
				}
			}
			s.observe(id, r, failedEvent("epoch", "test-end", "complete terminal fact"))
			if s.failed != nil || r.Terminal == nil {
				t.Fatalf("execution failed: %v", s.failed)
			}
			if ack && r.Floor != frames {
				t.Fatal("ACK cursor lost")
			}
			if !ack {
				if !r.BackpressureUsed || r.BackpressureAck != 0 {
					t.Fatal("expected one offline stall")
				}
				out := &p.LocalTurnResult{RunId: id}
				s.snapshot(out, r)
				if out.History != trimmed || out.Terminal == nil {
					t.Fatal("missing trimmed history or terminal")
				}
			}
			restarted, err := NewService(t.Context(), nil, s.dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			defer func() { restarted.StopAdmission(); restarted.Wait() }()
			restored := restarted.records[id]
			if restored == nil || restored.Last != r.Last || restored.Floor != r.Floor || restored.Terminal.GetEventJson() != r.Terminal.GetEventJson() {
				t.Fatal("restart lost durable facts")
			}
			replay, err := restarted.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: execution, StreamEpoch: "epoch", CommittedCursor: r.Floor})
			if err != nil {
				t.Fatal(err)
			}
			for cursor := r.Floor; cursor < r.Last; cursor++ {
				data, err := replay.Next(t.Context(), cursor)
				if err != nil {
					t.Fatal(err)
				}
				var frame p.AgentTurnEvent
				if err = proto.Unmarshal(data, &frame); err != nil || frame.Cursor != cursor+1 {
					t.Fatalf("restart replay cursor %d: %v", cursor+1, err)
				}
			}

		})
	}
}

func TestConcurrentJournalSubscriptionAndControl(t *testing.T) {
	runtime := newDependencyRuntime(t, nil)
	tr := runtime.run(t.TempDir(), nil, "", true)
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 0; i < 100; i++ {
			q := tr.steer()
			q.RequestId = "receipt-only"
			q.ReceiptOnly = true
			out := runtime.service.Control(runtime.ctx, runtime.route, q, true)
			if out.ErrorCode != "DELIVERY_UNKNOWN" {
				t.Errorf("receipt: %s", out.ErrorCode)
				return
			}
		}
	}()
	for i := uint64(2); i < 102; i++ {
		runtime.service.observe(tr.start.RunId, tr.stream.record, Event{Type: "text", StreamEpoch: tr.epoch, Seq: i, Raw: json.RawMessage(`{"type":"text","text":"content"}`)})
		if _, err := tr.stream.Next(runtime.ctx, i-1); err != nil {
			t.Fatal(err)
		}
		if err := tr.stream.Ack(&p.AgentTurnAck{RunId: tr.start.RunId, StreamEpoch: tr.epoch, CommittedCursor: i}, i); err != nil {
			t.Fatal(err)
		}
	}
	wg.Wait()
}
