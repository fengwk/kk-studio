package localagent

import (
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestParallelStartsAreAdmitted(t *testing.T) {
	cardRoot := t.TempDir()
	host := &startTestHost{startCalled: make(chan struct{}, 2)}
	s, err := NewService(t.Context(), host, filepath.Join(cardRoot, "local-turns"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 2 })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	route := Route{uuid.New(), uuid.New()}
	results := make(chan *p.LocalTurnResult, 2)
	for i := 0; i < 2; i++ {
		q := startRequest(nextTestID(), t.TempDir(), route, time.Now(), false)
		go func() { results <- s.Control(t.Context(), route, q, true) }()
	}
	for i := 0; i < 2; i++ {
		got := awaitFakeHostValue(t, results, "parallel START")
		if got.State != accepted || got.ErrorCode != "" {
			t.Fatalf("parallel START %d: %v", i, got)
		}
	}
	for i := 0; i < 2; i++ {
		awaitFakeHostValue(t, host.startCalled, "parallel host start")
	}
}
