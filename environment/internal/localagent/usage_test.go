package localagent

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func writeJournalFixture(t *testing.T, dir string, r *localjournal.Record) string {
	t.Helper()
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	id := uuid.New()
	if r.Authorization == nil {
		r.Authorization = &p.LocalLaunchAuthorization{TurnId: "66666666-6666-4666-8666-666666666666", ExecutionId: uuid.New(), DaemonInstanceId: uuid.New(), RouteGeneration: uuid.New(), IssuedAtMillis: time.Now().UnixMilli()}
	}
	if r.Requests == nil {
		r.Requests = make(map[string]localjournal.Receipt)
	}
	if r.Expires.IsZero() {
		r.Expires = time.Now().Add(time.Hour)
	}
	if r.Format == 0 {
		r.Format = 1
	}
	body, err := json.Marshal(r)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, id+".json")
	if err := native.WritePrivateFile(path, body); err != nil {
		t.Fatal(err)
	}
	return path
}

// The shared journal reader must understand the exact JSON persisted by the
// Local turn service, including unconfirmed and confirmed exits.
func TestJournalRecordsAreReadableByUsageGuard(t *testing.T) {
	cardRoot := t.TempDir()
	dir := filepath.Join(cardRoot, "local-turns")
	cases := []struct {
		name string
		rec  localjournal.Record
		want bool
	}{
		{name: "accepted", rec: localjournal.Record{State: accepted}, want: true},
		{name: "running", rec: localjournal.Record{State: running}, want: true},
		{name: "unconfirmed exit", rec: localjournal.Record{State: logicalEnd, Exit: &p.LocalTurnExit{Confirmed: false}}, want: true},
		{name: "confirmed exit", rec: localjournal.Record{State: exited, Exit: &p.LocalTurnExit{Confirmed: true}}, want: false},
		{name: "sealed", rec: localjournal.Record{State: notStarted, NoStartEvidence: p.LocalNoStartEvidence_LOCAL_NO_START_SEALED}, want: false},
		{name: "definitive rejection", rec: localjournal.Record{State: notStarted, NoStartEvidence: p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION}, want: false},
		{name: "pre-process failure", rec: localjournal.Record{State: notStarted, NoStartEvidence: p.LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE}, want: false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			path := writeJournalFixture(t, dir, &tc.rec)
			defer func() { _ = os.Remove(path) }()
			got, err := localjournal.InUse(cardRoot)
			if err != nil || got != tc.want {
				t.Fatalf("InUse = %v, %v; want %v", got, err, tc.want)
			}
		})
	}
}

func TestStartFinalAdmissionWaitsForSkillsLock(t *testing.T) {
	cardRoot := t.TempDir()
	host := &startTestHost{startCalled: make(chan struct{}, 1), startRelease: make(chan struct{})}
	s, err := NewService(t.Context(), host, filepath.Join(cardRoot, "local-turns"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 2 })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	lock, err := native.AcquireDirectoryLock(cardRoot, native.SkillsLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	locked := true
	releaseLock := func() {
		if locked {
			locked = false
			if err := lock.Close(); err != nil {
				t.Fatal(err)
			}
		}
	}
	defer releaseLock()
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(uuid.New(), t.TempDir(), route, time.Now(), false)
	result := make(chan *p.LocalTurnResult, 1)
	go func() { result <- s.Control(t.Context(), route, q, true) }()
	select {
	case got := <-result:
		t.Fatalf("START completed while skills lock was held: %v", got)
	case <-time.After(150 * time.Millisecond):
	}
	if host.startCount.Load() != 0 {
		t.Fatal("host launched while skills lock was held")
	}
	releaseLock()
	got := awaitFakeHostValue(t, result, "START reply after releasing skills lock")
	if got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("START after lock release: %v", got)
	}
	awaitFakeHostValue(t, host.startCalled, "host start after admission")
	if inUse, err := localjournal.InUse(cardRoot); err != nil || !inUse {
		t.Fatalf("admitted turn journal = %v, %v; want in use", inUse, err)
	}
	close(host.startRelease)
}

func TestStartProbeRunsBeforeSkillsLock(t *testing.T) {
	cardRoot := t.TempDir()
	host := &startTestHost{
		probeStarted: make(chan struct{}, 1),
		probeRelease: make(chan struct{}),
		startCalled:  make(chan struct{}, 1),
		startRelease: make(chan struct{}),
	}
	s, err := NewService(t.Context(), host, filepath.Join(cardRoot, "local-turns"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 2 })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	lock, err := native.AcquireDirectoryLock(cardRoot, native.SkillsLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	locked := true
	releaseLock := func() {
		if locked {
			locked = false
			if err := lock.Close(); err != nil {
				t.Fatal(err)
			}
		}
	}
	defer releaseLock()
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(uuid.New(), t.TempDir(), route, time.Now(), true)
	result := make(chan *p.LocalTurnResult, 1)
	go func() { result <- s.Control(t.Context(), route, q, true) }()
	awaitStartProbe(t, host, result)
	close(host.probeRelease)
	select {
	case got := <-result:
		t.Fatalf("START completed after probe while skills lock was held: %v", got)
	case <-time.After(150 * time.Millisecond):
	}
	if host.startCount.Load() != 0 {
		t.Fatal("host launched while skills lock was held")
	}
	releaseLock()
	got := awaitFakeHostValue(t, result, "START reply after probe and lock release")
	if got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("START after lock release: %v", got)
	}
	awaitFakeHostValue(t, host.startCalled, "host start after admission")
	close(host.startRelease)
}

func TestRuntimeLaunchDoesNotHoldSkillsLock(t *testing.T) {
	cardRoot := t.TempDir()
	host := &startTestHost{startCalled: make(chan struct{}, 1), startRelease: make(chan struct{})}
	s, err := NewService(t.Context(), host, filepath.Join(cardRoot, "local-turns"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 2 })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(uuid.New(), t.TempDir(), route, time.Now(), false)
	if got := s.Control(t.Context(), route, q, true); got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("START: %v", got)
	}
	awaitFakeHostValue(t, host.startCalled, "host start")
	lock, err := native.AcquireDirectoryLock(cardRoot, native.SkillsLockFileName)
	if err != nil {
		t.Fatalf("skills lock remained held during runtime launch: %v", err)
	}
	if err := lock.Close(); err != nil {
		t.Fatal(err)
	}
	close(host.startRelease)
}

func TestParallelStartsSerializeOnlyAdmission(t *testing.T) {
	cardRoot := t.TempDir()
	// A bound card already has a private root, but its first skills.lock can
	// be created concurrently by both requests.
	if err := native.EnsurePrivateDirectory(cardRoot); err != nil {
		t.Fatal(err)
	}
	host := &startTestHost{startCalled: make(chan struct{}, 2)}
	s, err := NewService(t.Context(), host, filepath.Join(cardRoot, "local-turns"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 2 })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	route := Route{uuid.New(), uuid.New()}
	results := make(chan *p.LocalTurnResult, 2)
	for i := 0; i < 2; i++ {
		q := startRequest(uuid.New(), t.TempDir(), route, time.Now(), false)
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
