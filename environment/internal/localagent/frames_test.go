package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
	"reflect"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestFramesPreserveFields(t *testing.T) {
	for _, kind := range []string{"text", "thinking", "tool", "step", "job", "input", "waiting", "resumed", "compaction", "question", "approval", "approval_closed", "subagent", "subagent_item", "subagent_dropped", "ended"} {
		t.Run(kind, func(t *testing.T) {
			turn := newTurn([32]byte{})
			epoch := turn.StreamEpoch()
			raw := fmt.Sprintf(`{"type":%q,"streamEpoch":%q,"seq":2,"step":7,"callId":"call","unknown":{"nested":[1,true,"value"]},"outcome":{"kind":"completed"}}`, kind, epoch)
			session := fmt.Sprintf(`{"type":"session","streamEpoch":%q,"seq":1,"nativeSessionId":"native"}`, epoch)
			var got []byte
			err := turn.read(strings.NewReader(session+"\n"+raw+"\n"), func(e Event) {
				if e.Type == kind {
					got, _ = json.Marshal(e)
				}
			})
			if err != nil {
				t.Fatal(err)
			}
			var wantValue, gotValue any
			if err = json.Unmarshal([]byte(raw), &wantValue); err != nil {
				t.Fatal(err)
			}
			if err = json.Unmarshal(got, &gotValue); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(wantValue, gotValue) {
				t.Fatalf("fields lost: %s", got)
			}
		})
	}
}

func TestRejectInvalidFrames(t *testing.T) {
	for _, kind := range []string{"session", "event", "turn_ended", "compact_ended", "input_handled", "error", "unknown"} {
		t.Run(kind, func(t *testing.T) {
			turn := newTurn([32]byte{})
			epoch := turn.StreamEpoch()
			frames := fmt.Sprintf("{\"type\":\"session\",\"streamEpoch\":%q,\"seq\":1,\"nativeSessionId\":\"n\"}\n{\"type\":%q,\"streamEpoch\":%q,\"seq\":2,\"nativeSessionId\":\"n\"}\n", epoch, kind, epoch)
			if err := turn.read(strings.NewReader(frames), nil); !errors.Is(err, errBridgeProtocol) {
				t.Fatalf("invalid frame was not a protocol violation: %v", err)
			}
		})
	}
}

func TestEndsWithoutSessionWhenItNeverOpened(t *testing.T) {
	turn := newTurn([32]byte{})
	frame := fmt.Sprintf("{\"type\":\"ended\",\"streamEpoch\":%q,\"seq\":1,\"outcome\":{\"kind\":\"failed\",\"code\":\"session_open_failed\"}}\n", turn.StreamEpoch())
	if err := turn.read(strings.NewReader(frame), nil); err != nil {
		t.Fatal(err)
	}
	if terminal := turn.Snapshot().Terminal; terminal == nil || !strings.Contains(string(terminal.Outcome), "session_open_failed") {
		t.Fatalf("native start failure was replaced: %+v", terminal)
	}
	text := newTurn([32]byte{})
	other := fmt.Sprintf("{\"type\":\"text\",\"streamEpoch\":%q,\"seq\":1,\"step\":1,\"text\":\"x\"}\n", text.StreamEpoch())
	if text.read(strings.NewReader(other), nil) == nil {
		t.Fatal("output before session was accepted")
	}
}

func TestStopJobCapability(t *testing.T) {
	turn := newTurn([32]byte{})
	close(turn.ready)
	if _, err := turn.control(t.Context(), command{Type: "stop_job", JobID: "job"}); err != ErrUnsupported {
		t.Fatalf("expected unsupported, got %v", err)
	}
}

func TestFailedEventShape(t *testing.T) {
	data, err := json.Marshal(failedEvent("epoch", "runtime_exited", "exited"))
	if err != nil {
		t.Fatal(err)
	}
	var fields map[string]any
	if err = json.Unmarshal(data, &fields); err != nil {
		t.Fatal(err)
	}
	if fields["type"] != "ended" || fields["streamEpoch"] != "epoch" || fields["outcome"].(map[string]any)["kind"] != "failed" {
		t.Fatalf("invalid failure: %s", data)
	}
}

// The server rejects frames with a missing sequence or unknown fields, so an end reported by the
// Daemon itself must be a regular frame; otherwise every crash reads as a protocol error.
func TestDaemonReportedEndIsARegularFrame(t *testing.T) {
	for _, last := range []uint64{0, 3} {
		s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { s.StopAdmission(); s.Wait() })
		id := uuid.New()
		r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: uuid.New(), ExecutionId: uuid.New()}, State: running, Requests: map[string]requestReceipt{}, Expires: time.Now().Add(journalWindow)}
		s.records[id] = r
		for seq := uint64(1); seq <= last; seq++ {
			raw := fmt.Sprintf(`{"type":"text","streamEpoch":"epoch","seq":%d,"step":1,"text":"x"}`, seq)
			s.observe(id, r, Event{Type: "text", StreamEpoch: "epoch", Seq: seq, Raw: json.RawMessage(raw)})
		}
		s.observe(id, r, failedEvent(r.Epoch, "runtime_exited", "bridge exited"))
		if s.failed != nil || r.Terminal == nil {
			t.Fatalf("end was not recorded: %v", s.failed)
		}
		var event p.AgentTurnEvent
		if err := proto.Unmarshal(r.Events[len(r.Events)-1], &event); err != nil {
			t.Fatal(err)
		}
		var frame map[string]any
		if err := json.Unmarshal([]byte(event.GetTerminal().GetEventJson()), &frame); err != nil {
			t.Fatal(err)
		}
		if len(frame) != 4 || frame["type"] != "ended" || frame["seq"] != float64(last+1) || frame["streamEpoch"] != r.Epoch || r.Epoch == "" || event.Cursor != last+1 {
			t.Fatalf("invalid terminal frame: %v", frame)
		}
		if frame["outcome"].(map[string]any)["code"] != "runtime_exited" {
			t.Fatalf("cause was lost: %v", frame)
		}
	}
}

func TestJournalAndSubscriptionPreserveFrames(t *testing.T) {
	s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id, execution := uuid.New(), uuid.New()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: "66666666-6666-4666-8666-666666666666", ExecutionId: execution}, State: running, Epoch: "epoch", Expires: time.Now().Add(journalWindow), Requests: make(map[string]requestReceipt)}
	s.records[id] = r
	sub, err := s.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: execution, StreamEpoch: "epoch"})
	if err != nil {
		t.Fatal(err)
	}
	for i, kind := range []string{"session", "text", "thinking", "tool", "step", "job", "input", "waiting", "resumed", "compaction", "question", "approval", "approval_closed", "subagent", "subagent_item", "subagent_dropped", "ended"} {
		raw := fmt.Sprintf(`{"type":%q,"streamEpoch":"epoch","seq":%d,"step":4,"callId":"call","extra":{"all":[1,true]},"outcome":{"kind":"completed"}}`, kind, i+1)
		s.observe(id, r, Event{Type: kind, StreamEpoch: "epoch", Raw: json.RawMessage(raw)})
		data, err := sub.Next(t.Context(), uint64(i))
		if err != nil {
			t.Fatal(err)
		}
		var event p.AgentTurnEvent
		if err = proto.Unmarshal(data, &event); err != nil {
			t.Fatal(err)
		}
		body := event.GetRuntimeEventJson()
		if kind == "ended" {
			body = event.GetTerminal().GetEventJson()
		}
		if body != raw {
			t.Fatalf("%s lost fields: %s", kind, body)
		}
		disk := readTestRecord(t, s.file(id))
		var stored p.AgentTurnEvent
		if err = proto.Unmarshal(disk.Events[i], &stored); err != nil {
			t.Fatal(err)
		}
		if !proto.Equal(&event, &stored) {
			t.Fatalf("%s changed in journal", kind)
		}
	}
}

func TestLiveRunSurvivesClockAdvance(t *testing.T) {
	s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id := uuid.New()
	start := time.Now()
	s.mu.Lock()
	s.now = func() time.Time { return start.Add(25 * time.Hour) }
	r := &journalRecord{Expires: start.Add(journalWindow)}
	s.records[id] = r
	s.live[id] = &liveTurn{}
	s.prune(s.admissionNow())
	if s.records[id] != r {
		t.Error("live run expired after clock advance")
	}
	delete(s.live, id)
	delete(s.records, id)
	s.mu.Unlock()
}

func TestSteerRequestAndStopJobCommands(t *testing.T) {
	for _, kind := range []string{"steer", "stop_job"} {
		t.Run(kind, func(t *testing.T) {
			turn := newTurn([32]byte{})
			turn.state.Capabilities = Capabilities{Steer: true, StopJob: true}
			close(turn.ready)
			h := &host{turns: map[string]*Turn{"run": turn}}
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			done := make(chan struct{})
			go func() {
				defer close(done)
				if kind == "steer" {
					_, _ = h.Steer(ctx, "run", "request-identity", "original input")
				} else {
					_, _ = h.StopJob(ctx, "run", "job-identity")
				}
			}()
			var cmd command
			select {
			case raw := <-turn.outbound:
				if err := json.Unmarshal(raw, &cmd); err != nil {
					t.Fatal(err)
				}
			case <-t.Context().Done():
				t.Fatal(t.Context().Err())
			}
			if cmd.Type != kind || (kind == "steer" && (cmd.RequestID != "request-identity" || cmd.Input != "original input")) || (kind == "stop_job" && cmd.JobID != "job-identity") {
				t.Fatalf("invalid command: %+v", cmd)
			}
			cancel()
			<-done
		})
	}
}

func TestInvalidTerminalOutcomeIsRecordedAsFailure(t *testing.T) {
	for i, outcome := range []string{`"broken"`, `[1,2]`, `null`, `{"kind":""}`} {
		t.Run(fmt.Sprint(i), func(t *testing.T) {
			s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			defer func() { s.StopAdmission(); s.Wait() }()
			id := uuid.New()
			r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: "66666666-6666-4666-8666-666666666666", ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Expires: time.Now().Add(journalWindow), Requests: make(map[string]requestReceipt)}
			s.records[id] = r
			raw := fmt.Sprintf(`{"type":"ended","streamEpoch":"epoch","seq":1,"outcome":%s}`, outcome)
			s.observe(id, r, Event{Type: "ended", StreamEpoch: "epoch", Seq: 1, Raw: json.RawMessage(raw)})
			var frame struct {
				Outcome struct {
					Kind string `json:"kind"`
					Code string `json:"code"`
				} `json:"outcome"`
			}
			if r.Terminal == nil || json.Unmarshal([]byte(r.Terminal.EventJson), &frame) != nil || frame.Outcome.Kind != "failed" || frame.Outcome.Code == "" || r.State != logicalEnd {
				t.Fatalf("outcome %s recorded as %+v, want a failed terminal fact", outcome, r.Terminal)
			}
			exitCode := 1
			exitSignal := "SIGTERM"
			s.finish(id, r, &ScopeExit{Confirmed: true, Status: native.ProcessExit{Code: &exitCode, Signal: &exitSignal}})
			if s.failed != nil || r.Exit == nil || !r.Exit.Confirmed || r.State != exited {
				t.Fatalf("outcome %s finish recorded state=%v exit=%+v failed=%v, want confirmed exit", outcome, r.State, r.Exit, s.failed)
			}
		})
	}
}

func TestTerminalFactBoundsMessage(t *testing.T) {
	raw := fmt.Sprintf(`{"type":"ended","streamEpoch":"epoch","seq":9,"outcome":{"kind":"failed","code":"failure","message":%q}}`, strings.Repeat("界", 100000))
	e := Event{Type: "ended", StreamEpoch: "epoch", Seq: 9, Raw: json.RawMessage(raw)}
	fact, err := terminalFact(e)
	if err != nil {
		t.Fatal(err)
	}
	var decoded struct {
		Type    string `json:"type"`
		Outcome struct {
			Message string `json:"message"`
		} `json:"outcome"`
	}
	if err := json.Unmarshal([]byte(fact.EventJson), &decoded); err != nil {
		t.Fatal(err)
	}
	if decoded.Type != "ended" || len(decoded.Outcome.Message) > 4096 || !utf8.ValidString(decoded.Outcome.Message) {
		t.Fatal("unbounded terminal fact")
	}
	body, err := json.Marshal(e)
	if err != nil || string(body) != raw {
		t.Fatal("original terminal body changed")
	}
}
