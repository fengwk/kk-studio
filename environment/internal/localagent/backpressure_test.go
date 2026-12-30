package localagent

import (
	"encoding/json"
	"fmt"
	"google.golang.org/protobuf/proto"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

// The fake clock only advances while the producer waits, so slow disks cannot look like a second wait.
func TestOfflineBackpressureWaitsOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
		if err != nil {
			t.Fatal(err)
		}
		defer func() { s.StopAdmission(); s.Wait() }()
		id := nextTestID()
		r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(journalWindow)}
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
			id, execution := nextTestID(), nextTestID()
			r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(journalWindow)}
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
				if !r.backpressureUsed || r.backpressureAck != 0 {
					t.Fatal("expected one offline stall")
				}
				out := &p.LocalTurnResult{RunId: proto.Int64(id)}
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
	// The fixture deadline closes the bridge. Count blocked waits, not time spent syncing each frame to disk.
	synctest.Test(t, exerciseConcurrentJournal)
}

func exerciseConcurrentJournal(t *testing.T) {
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
	defer wg.Wait()
	for i := uint64(2); i < 102; i++ {
		runtime.service.observe(tr.start.GetRunId(), tr.stream.record, Event{Type: "text", StreamEpoch: tr.epoch, Seq: i, Raw: json.RawMessage(`{"type":"text","text":"content"}`)})
		if _, err := tr.stream.Next(runtime.ctx, i-1); err != nil {
			if err == ErrJournalGap {
				t.Fatalf("journal gap at frame %d", i)
			}
			if runtime.ctx.Err() != nil {
				t.Fatalf("fixture expired at frame %d: %v", i, err)
			}
			t.Fatalf("stream ended at frame %d: %v", i, err)
		}
		if err := tr.stream.Ack(&p.AgentTurnAck{RunId: tr.start.GetRunId(), StreamEpoch: tr.epoch, CommittedCursor: i}, i); err != nil {
			t.Fatal(err)
		}
	}
}

func TestSubagentContentYieldsToConversationEvents(t *testing.T) {
	s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id := nextTestID()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(journalWindow)}
	s.records[id] = r
	observe := func(kind, fields string) {
		raw := json.RawMessage(fmt.Sprintf(`{"type":%q,"streamEpoch":"epoch","seq":%d,%s}`, kind, r.Last+1, fields))
		s.observe(id, r, Event{Type: kind, StreamEpoch: "epoch", Raw: raw})
	}
	last := func() string {
		var event p.AgentTurnEvent
		if err := proto.Unmarshal(r.Events[len(r.Events)-1], &event); err != nil {
			t.Fatal(err)
		}
		return event.GetRuntimeEventJson()
	}
	observe("text", `"step":1,"text":"first"`)
	item := `"subagentId":"s","index":0,"kind":"text","text":"` + strings.Repeat("x", 8<<10) + `"`
	for range 4 * bodyBudget / (8 << 10) {
		observe("subagent_item", item)
	}
	if want := fmt.Sprintf(`{"type":"subagent_dropped","streamEpoch":"epoch","seq":%d,"subagentId":"s"}`, r.Last); last() != want {
		t.Fatalf("subagent content was kept beyond its share: %.200s", last())
	}
	if r.Floor != 0 || r.bodyBytes > bodyBudget*3/4 {
		t.Fatalf("subagent content displaced conversation events: floor %d, %d bytes", r.Floor, r.bodyBytes)
	}
	observe("text", `"step":1,"text":"second"`)
	if !strings.Contains(last(), "second") {
		t.Fatalf("conversation event was dropped: %s", last())
	}
}
