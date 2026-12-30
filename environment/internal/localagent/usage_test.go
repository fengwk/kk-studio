package localagent

import (
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestParallelStartsAreAdmitted(t *testing.T) {
	cardRoot := t.TempDir()
	host := &startTestHost{startCalled: make(chan struct{}, 2), startRelease: make(chan struct{})}
	release := sync.OnceFunc(func() { close(host.startRelease) })
	defer release()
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
	start := func() *p.LocalTurnResult {
		return s.Control(t.Context(), route, startRequest(nextTestID(), cardRoot, route, time.Now(), false), true)
	}
	if got := start(); got.State != notStarted || got.ErrorCode != "CAPACITY" {
		t.Fatalf("third START while both slots held: %v", got)
	}
	release()
	s.work.Wait()
	if got := start(); got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("START after release: %v", got)
	}
	s.work.Wait()
	if calls := host.startCount.Load(); calls != 3 {
		t.Fatalf("host starts=%d, want 3", calls)
	}
}
