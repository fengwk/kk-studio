package localagent

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestLegacyJournalDoesNotBlockStartup(t *testing.T) {
	for _, confirmed := range []bool{true, false} {
		name := "unconfirmed"
		if confirmed {
			name = "exited"
		}
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			if err := native.EnsurePrivateDirectory(dir); err != nil {
				t.Fatal(err)
			}
			id := uuid.New()
			old := map[string]any{"Authorization": &p.LocalLaunchAuthorization{ExecutionId: uuid.New()}, "State": running, "Expires": time.Now().Add(time.Hour), "Requests": map[string]any{}, "OldUnknownField": true}
			if confirmed {
				old["Exit"] = &p.LocalTurnExit{Confirmed: true}
			}
			body, err := json.Marshal(old)
			if err != nil {
				t.Fatal(err)
			}
			path := filepath.Join(dir, id+".json")
			if err = native.WritePrivateFile(path, body); err != nil {
				t.Fatal(err)
			}
			s, err := NewService(t.Context(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
			if err != nil {
				t.Fatal(err)
			}
			defer func() { s.StopAdmission(); s.Wait() }()
			if confirmed {
				if _, err = os.Stat(path); !os.IsNotExist(err) {
					t.Fatal("obsolete exited record retained")
				}
			} else {
				r := s.records[id]
				if r == nil || !r.Unconfirmed() {
					t.Fatal("unconfirmed exit lost")
				}
				out := &p.LocalTurnResult{RunId: id}
				s.snapshot(out, r)
				if out.State != unknown || out.Exit.GetConfirmed() {
					t.Fatal("invented exit evidence")
				}
			}
		})
	}
}

func TestEventWriteFailureClosesDelivery(t *testing.T) {
	s, err := NewService(t.Context(), nil, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id := uuid.New()
	// Reuse a persisted metadata fixture, then make the event destination unwritable.
	r := &localjournal.Record{Authorization: &p.LocalLaunchAuthorization{ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Requests: map[string]localjournal.Receipt{}, Expires: time.Now().Add(time.Hour)}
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
	r := &localjournal.Record{Authorization: &p.LocalLaunchAuthorization{ExecutionId: uuid.New()}, State: running, Epoch: "epoch", Requests: map[string]localjournal.Receipt{}, Expires: time.Now().Add(time.Hour)}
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
