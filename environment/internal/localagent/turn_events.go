package localagent

import (
	"crypto/rand"
	"encoding/json"
	"time"
	"unicode/utf8"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const bodyBackpressureGrace = 2 * time.Second

func terminalEvent(kind string) bool {
	switch kind {
	case "ended":
		return true
	}
	return false
}

func (s *Service) observe(id string, r *journalRecord, e Event) {
	body, err := json.Marshal(e)
	if err != nil {
		s.mu.Lock()
		s.failed = err
		s.notify()
		s.mu.Unlock()
		return
	}
	isTerminal := terminalEvent(e.Type)
	var deadline time.Time
	var waitingAck uint64
	for {
		s.mu.Lock()
		if r.Terminal != nil || s.failed != nil {
			s.mu.Unlock()
			return
		}
		if r.Epoch == "" {
			r.Epoch = e.StreamEpoch
		}
		event := &p.AgentTurnEvent{}
		if isTerminal {
			if e.Raw == nil {
				// The Daemon reports this end itself; make it the next frame of the stream.
				if r.Epoch == "" {
					r.Epoch = rand.Text()
				}
				e.StreamEpoch, e.Seq = r.Epoch, r.Last+1
				body = []byte(terminalFact(e).EventJson)
			}
			r.State, r.Question = logicalEnd, ""
			// Keep the terminal outcome independently of replayable stream bodies.
			r.Terminal = terminalFact(e)
			event.Body = &p.AgentTurnEvent_Terminal{Terminal: &p.LocalTurnTerminal{EventJson: string(body)}}
		} else {
			event.Body = &p.AgentTurnEvent_RuntimeEventJson{RuntimeEventJson: string(body)}
		}
		preview := proto.CloneOf(event)
		preview.RunId, preview.StreamEpoch, preview.Cursor = id, r.Epoch, r.Last+1
		data, marshalErr := proto.Marshal(preview)
		if marshalErr != nil {
			s.failed = marshalErr
			s.notify()
			s.mu.Unlock()
			return
		}
		if !isTerminal {
			floor := r.Floor
			bytes := r.BodyBytes + len(data)
			for bytes > bodyBudget && floor < r.Last {
				bytes -= len(r.Events[floor-r.Floor])
				floor++
			}
			if bytes > bodyBudget {
				floor = r.Last + 1
			}
			if floor > r.Ack && (!r.backpressureUsed || r.backpressureAck != r.Ack) && !s.closing {
				// Only ACK progress starts a new stall; unrelated notifications
				// must neither spend nor restart its grace period.
				now := time.Now()
				if deadline.IsZero() || waitingAck != r.Ack {
					deadline = now.Add(bodyBackpressureGrace)
					waitingAck = r.Ack
				}
				if now.Before(deadline) {
					changed := s.changed
					remaining := time.Until(deadline)
					s.mu.Unlock()
					timer := time.NewTimer(remaining)
					select {
					case <-changed:
					case <-s.stopped:
					case <-timer.C:
					}
					if !timer.Stop() {
						select {
						case <-timer.C:
						default:
						}
					}
					continue
				}
				r.backpressureUsed, r.backpressureAck = true, r.Ack
			}

			if e.Type == "session" {
				r.State = running
			}
			if e.Type == "question" {
				r.Question = e.RequestID
			}
		}
		s.append(id, r, event)
		s.mu.Unlock()
		return
	}
}

func (s *Service) finish(id string, r *journalRecord, scope *ScopeExit) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.live, id)
	r.Question = ""
	r.Expires = s.admissionNow().Add(journalWindow)
	if scope != nil {
		r.Exit = &p.LocalTurnExit{Confirmed: scope.Confirmed, Signal: scope.Status.Signal}
		if scope.Status.Code != nil {
			r.Exit.Code = proto.Int32(int32(*scope.Status.Code))
		}
		if scope.Confirmed {
			r.State = exited
			r.clearHolds()
		}
		if s.append(id, r, &p.AgentTurnEvent{Body: &p.AgentTurnEvent_Exit{Exit: r.Exit}}) && scope.Confirmed {
			s.releaseHoldsLocked(id)
		}
		return
	}
	// The host definitively failed before creating a scope.
	r.State = notStarted
	r.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE
	r.clearHolds()
	if s.save(id, r) {
		s.releaseHoldsLocked(id)
	}
}

func (s *Service) append(id string, r *journalRecord, e *p.AgentTurnEvent) bool {
	if r.Epoch == "" {
		return s.save(id, r)
	}
	r.Last++
	e.RunId, e.StreamEpoch, e.Cursor = id, r.Epoch, r.Last
	data, err := proto.Marshal(e)
	if err != nil {
		s.failed = err
		s.notify()
		return false
	}
	r.Events = append(r.Events, data)
	r.BodyBytes += len(data)
	for r.BodyBytes > bodyBudget {
		r.trim(r.Floor + 1)
	}
	return s.save(id, r)
}

func terminalFact(e Event) *p.LocalTurnTerminal {
	var outcome struct {
		Kind    string `json:"kind"`
		Code    string `json:"code,omitempty"`
		Message string `json:"message,omitempty"`
	}
	var fields struct {
		Outcome json.RawMessage `json:"outcome"`
	}
	body, _ := json.Marshal(e)
	_ = json.Unmarshal(body, &fields)
	_ = json.Unmarshal(fields.Outcome, &outcome)
	if len(outcome.Kind) > 64 {
		outcome.Kind = truncateUTF8(outcome.Kind, 64)
	}
	if len(outcome.Message) > 4096 {
		outcome.Message = truncateUTF8(outcome.Message, 4096)
	}
	if len(outcome.Code) > 256 {
		outcome.Code = truncateUTF8(outcome.Code, 256)
	}
	fact, _ := json.Marshal(struct {
		Type        string `json:"type"`
		StreamEpoch string `json:"streamEpoch"`
		Seq         uint64 `json:"seq,omitempty"`
		Outcome     any    `json:"outcome"`
	}{"ended", e.StreamEpoch, e.Seq, outcome})
	return &p.LocalTurnTerminal{EventJson: string(fact)}
}

// truncateUTF8 cuts value to at most limit bytes without leaving a partial rune.
func truncateUTF8(value string, limit int) string {
	if len(value) <= limit {
		return value
	}
	value = value[:limit]
	for !utf8.ValidString(value) {
		value = value[:len(value)-1]
	}
	return value
}
