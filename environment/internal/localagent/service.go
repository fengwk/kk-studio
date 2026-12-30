package localagent

import (
	"context"
	"crypto/sha256"
	"errors"
	"log/slog"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	unknown    = p.LocalTurnState_LOCAL_TURN_UNKNOWN
	notStarted = p.LocalTurnState_LOCAL_TURN_NOT_STARTED
	accepted   = p.LocalTurnState_LOCAL_TURN_ACCEPTED
	running    = p.LocalTurnState_LOCAL_TURN_RUNNING
	logicalEnd = p.LocalTurnState_LOCAL_TURN_LOGICAL_END
	exited     = p.LocalTurnState_LOCAL_TURN_EXITED
	complete   = p.LocalTurnHistory_LOCAL_HISTORY_COMPLETE
	trimmed    = p.LocalTurnHistory_LOCAL_HISTORY_TRIMMED
	expired    = p.LocalTurnHistory_LOCAL_HISTORY_EXPIRED
	wrongEpoch = p.LocalTurnHistory_LOCAL_HISTORY_EPOCH_MISMATCH
)

// Route is taken from the authenticated control connection, never from a
// free-standing worker lease. Authorization is immutable across retries.
type Route struct{ Instance, Generation string }

type Service struct {
	journalCheckpoint func(string) error
	host              LocalRuntimeHost
	temp              *temp.Manager
	registry          *executionipc.Registry
	ipc, dir          string
	limit             func() int
	mu                sync.Mutex
	records           map[int64]*journalRecord
	live              map[int64]*liveTurn
	starting          map[int64]bool
	tempHolds         map[int64]map[string][]func()
	changed           chan struct{}
	failed            error
	closing           bool
	now               func() time.Time
	admissionMillis   int64 // nondecreasing wall-clock projection, guarded by mu
	stopped           chan struct{}
	swept             chan struct{}
	work              sync.WaitGroup
}

type liveTurn struct {
	ready     chan struct{}
	revoke    func()
	preparing map[string][32]byte // STEER reservations before any dispatch intent is persisted
}

func NewService(ctx context.Context, host LocalRuntimeHost, dir, ipc string, registry *executionipc.Registry, temporaryResources *temp.Manager, limit func() int) (*Service, error) {
	if registry == nil || ipc == "" || limit == nil {
		return nil, errors.New("local turn service is not configured")
	}
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		return nil, err
	}
	s := &Service{host: host, temp: temporaryResources, registry: registry, ipc: ipc, dir: dir, limit: limit, records: make(map[int64]*journalRecord), live: make(map[int64]*liveTurn), starting: make(map[int64]bool), tempHolds: make(map[int64]map[string][]func()), changed: make(chan struct{}), now: time.Now, stopped: make(chan struct{}), swept: make(chan struct{})}
	if err := s.load(); err != nil {
		return nil, err
	}
	// A run left active by a killed Daemon can never produce another frame. Its logical end is
	// certain; the process exit stays unconfirmed because nothing observed it.
	for id, r := range s.records {
		if r.Terminal == nil && (r.State == accepted || r.State == running) {
			s.observe(id, r, failedEvent(r.Epoch, "runtime_exited", "the Daemon stopped while this run was active"))
		}
	}
	if s.failed != nil {
		return nil, s.failed
	}
	go func() {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		defer close(s.swept)
		for {
			select {
			case <-ctx.Done():
				return
			case <-s.stopped:
				return
			case <-ticker.C:
				func() {
					defer func() {
						if recovered := recover(); recovered != nil {
							slog.Error("Local turn sweeper panicked", "panic", recovered)
						}
					}()
					s.mu.Lock()
					defer s.mu.Unlock()
					if s.failed == nil && !s.closing {
						s.prune(s.admissionNow())
					}
				}()
			}
		}
	}()
	return s, nil
}

// StopAdmission fences new work before the owner shuts down the supervisor.
func (s *Service) StopAdmission() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closing {
		s.closing = true
		close(s.stopped)
		s.notify()
	}
}

// Wait must be called after shutting down the process supervisor.
func (s *Service) Wait() { <-s.swept; s.work.Wait() }

// Pruning and authorization decisions share this nondecreasing wall clock under mu.
// Once this instance proves an offer too old to admit, no START can become fresh.
func (s *Service) admissionNow() time.Time {
	s.admissionMillis = max(s.admissionMillis, s.now().UnixMilli())
	return time.UnixMilli(s.admissionMillis)
}

func (s *Service) authorizationAge(auth *p.LocalLaunchAuthorization) time.Duration {
	return s.admissionNow().Sub(time.UnixMilli(auth.GetIssuedAtMillis()))
}

func (s *Service) Control(ctx context.Context, route Route, q *p.LocalTurnControl, allowLaunch bool) *p.LocalTurnResult {
	return s.ControlWithAdmission(ctx, route, q, allowLaunch, nil)
}

// ControlWithAdmission lets the runtime hold its admission gate across the
// final journal acceptance point. The probe itself always runs outside both locks.
func (s *Service) ControlWithAdmission(ctx context.Context, route Route, q *p.LocalTurnControl, allowLaunch bool, gate func(func(bool) *p.LocalTurnResult) *p.LocalTurnResult) *p.LocalTurnResult {
	out := &p.LocalTurnResult{RequestId: q.GetRequestId()}
	query := q.GetListModels() != nil || q.GetInventory() != nil || q.GetProbe() != nil
	if !query && q.GetRunId() > 0 {
		out.RunId = proto.Int64(q.GetRunId())
	}
	if (!query && out.RunId == nil) || (query && q.RunId != nil) || q.GetRequestId() == "" || len(q.GetRequestId()) > 256 || (q.GetReceiptOnly() && q.GetAnswer() == nil && q.GetSteer() == nil) {
		out.ErrorCode = "INVALID_REQUEST"
		return out
	}
	s.mu.Lock()
	if s.closing || ctx.Err() != nil {
		s.mu.Unlock()
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	s.work.Add(1)
	s.mu.Unlock()
	defer s.work.Done()
	if query := q.GetListModels(); query != nil {
		return s.listModels(ctx, query, out)
	}
	if query := q.GetInventory(); query != nil {
		return s.inventory(ctx, query, out)
	}
	if probe := q.GetProbe(); probe != nil {
		return s.probe(ctx, probe, out)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.prune(s.admissionNow())
	if s.failed != nil {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	switch action := q.Action.(type) {
	case *p.LocalTurnControl_Start:
		s.mu.Unlock()
		result := s.startControl(ctx, route, out, action.Start, false, allowLaunch, gate)
		s.mu.Lock()
		return result
	case *p.LocalTurnControl_Compact:
		s.mu.Unlock()
		result := s.startControl(ctx, route, out, action.Compact, true, allowLaunch, gate)
		s.mu.Lock()
		return result
	case *p.LocalTurnControl_Attach:
		a := action.Attach
		if a.GetSealIfUnstarted() {
			s.seal(route, out, a.GetAuthorization())
			if out.ErrorCode != "" || out.NoStartEvidence == p.LocalNoStartEvidence_LOCAL_NO_START_SEALED {
				return out
			}
		}
		r := s.reconcile(route, out, a.GetAuthorization())
		if r != nil {
			switch {
			case a.GetStreamEpoch() != r.Epoch && (a.GetStreamEpoch() != "" || a.GetCommittedCursor() != 0):
				out.History = wrongEpoch
			case a.CommittedCursor < r.Floor:
				out.History = trimmed
			case a.CommittedCursor > r.Last:
				out.ErrorCode = "INVALID_CURSOR"
			default:
				if r.Epoch != "" {
					out.History = complete
				}
			}
		}
		return out
	case *p.LocalTurnControl_Approve:
		return s.approve(ctx, action.Approve, out)
	default:
		return s.interact(ctx, route, q, out)
	}
}

func (s *Service) seal(route Route, out *p.LocalTurnResult, auth *p.LocalLaunchAuthorization) {
	if auth.GetExecutionId() <= 0 || auth.GetControlId() <= 0 || !uuid.Canonical(auth.GetDaemonInstanceId()) || !uuid.Canonical(auth.GetRouteGeneration()) || auth.GetIssuedAtMillis() <= 0 {
		out.ErrorCode = "INVALID_AUTHORIZATION"
		return
	}
	out.ExecutionId = proto.Int64(auth.ExecutionId)
	if r := s.records[out.GetRunId()]; r != nil {
		if !proto.Equal(auth, r.Authorization) {
			out.ErrorCode = "IDENTITY_CONFLICT"
			return
		}
		s.snapshot(out, r)
		return
	}
	age := s.authorizationAge(auth)
	if auth.DaemonInstanceId != route.Instance || auth.RouteGeneration != route.Generation || age < -launchClockSkew || age >= journalWindow {
		if age >= journalWindow && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation {
			out.History = expired
		}
		return
	}
	if age >= launchWindow {
		// No admission record exists, and even an in-flight START must recheck age
		// at its final admission point under this same lock. No tombstone needed.
		out.State = notStarted
		out.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_SEALED
		return
	}
	if len(s.records) >= maxRecords {
		out.ErrorCode = "CAPACITY"
		return
	}
	r := &journalRecord{Authorization: proto.CloneOf(auth), State: notStarted, NoStartEvidence: p.LocalNoStartEvidence_LOCAL_NO_START_SEALED, Requests: make(map[string]requestReceipt), Expires: time.UnixMilli(auth.IssuedAtMillis).Add(journalWindow)}
	if !s.save(out.GetRunId(), r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return
	}
	s.records[out.GetRunId()] = r
	s.snapshot(out, r)
}

func (s *Service) reconcile(route Route, out *p.LocalTurnResult, auth *p.LocalLaunchAuthorization) *journalRecord {
	if auth.GetExecutionId() <= 0 || auth.GetControlId() <= 0 || !uuid.Canonical(auth.GetDaemonInstanceId()) || !uuid.Canonical(auth.GetRouteGeneration()) || auth.GetIssuedAtMillis() <= 0 {
		out.ErrorCode = "INVALID_AUTHORIZATION"
		return nil
	}
	out.ExecutionId = proto.Int64(auth.ExecutionId)
	if r := s.records[out.GetRunId()]; r != nil {
		if !proto.Equal(auth, r.Authorization) {
			out.ErrorCode = "IDENTITY_CONFLICT"
			return nil
		}
		s.snapshot(out, r)
		return r
	}
	age := s.authorizationAge(auth)
	switch {
	case age >= journalWindow:
		out.History = expired
	case age >= -launchClockSkew && age < launchWindow && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation:
		out.State = notStarted
	}
	return nil
}

func (s *Service) snapshot(out *p.LocalTurnResult, r *journalRecord) {
	out.ExecutionId = proto.Int64(r.Authorization.ExecutionId)
	out.State = r.State
	out.History = complete
	if r.Floor > r.Ack {
		out.History = trimmed
	}
	out.StreamEpoch, out.AckedCursor, out.LastCursor = r.Epoch, r.Ack, r.Last
	out.QuestionId = ""
	if s.live[out.GetRunId()] != nil && r.Terminal == nil {
		out.QuestionId = r.Question
	}
	// These are immutable after assignment, including across ACK/pruning.
	out.Terminal, out.Exit = r.Terminal, r.Exit
	out.NoStartEvidence = r.NoStartEvidence
}

func digest(pmsg proto.Message) [32]byte {
	raw, _ := proto.MarshalOptions{Deterministic: true}.Marshal(pmsg)
	return sha256.Sum256(raw)
}
