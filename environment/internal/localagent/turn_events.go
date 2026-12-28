package localagent

import (
	"crypto/rand"
	"encoding/json"
	"errors"
	"log/slog"
	"time"
	"unicode/utf8"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const bodyBackpressureGrace = 2 * time.Second

func terminalEvent(kind string) bool {
	return kind == "ended"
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
		if e.Type == "subagent_item" && r.bodyBytes+len(body) > bodyBudget/2 {
			// Subagent content is for viewing only. While the Server is behind it
			// must not push unread conversation events out of the buffer.
			if dropped, dropErr := droppedSubagentItem(body); dropErr == nil {
				body = dropped
			}
		}
		if isTerminal {
			if e.Raw == nil {
				// The Daemon reports this end itself; make it the next frame of the stream.
				if r.Epoch == "" {
					r.Epoch = rand.Text()
				}
				e.StreamEpoch, e.Seq = r.Epoch, r.Last+1
			}
			fact, factErr := terminalFact(e)
			if factErr != nil {
				slog.Warn("Local runtime ended with an unreadable terminal outcome", "nativeExecutionId", id, "error", factErr)
				if r.Epoch == "" {
					r.Epoch = rand.Text()
				}
				e.StreamEpoch, e.Seq = r.Epoch, r.Last+1
				failed := failedEvent(e.StreamEpoch, "local_protocol_error", "local runtime reported an invalid terminal outcome")
				failed.Seq = e.Seq
				fact, _ = terminalFact(failed)
				body = []byte(fact.EventJson)
			} else if e.Raw == nil {
				body = []byte(fact.EventJson)
			}
			r.State, r.Question = logicalEnd, ""
			// Keep the terminal outcome independently of replayable stream bodies.
			r.Terminal = fact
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
			bytes := r.bodyBytes + len(data)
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

func droppedSubagentItem(body []byte) ([]byte, error) {
	var item struct {
		Type        string `json:"type"`
		StreamEpoch string `json:"streamEpoch"`
		Seq         uint64 `json:"seq"`
		SubagentID  string `json:"subagentId"`
	}
	if err := json.Unmarshal(body, &item); err != nil {
		return nil, err
	}
	item.Type = "subagent_dropped"
	return json.Marshal(item)
}

func (s *Service) finish(id string, r *journalRecord, scope *ScopeExit) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.live, id)
	r.Question = ""
	r.Expires = s.admissionNow().Add(journalWindow)
	if scope != nil {
		r.Exit = &p.LocalTurnExit{Confirmed: scope.Confirmed}
		var code any
		if scope.Status.Code != nil {
			code = *scope.Status.Code
		}
		var signal any
		if scope.Status.Signal != nil {
			signal = *scope.Status.Signal
		}
		slog.Debug("Local turn process scope settled", "nativeExecutionId", id, "confirmed", scope.Confirmed, "code", code, "signal", signal)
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
	r.bodyBytes += len(data)
	for r.bodyBytes > bodyBudget {
		r.trim(r.Floor + 1)
	}
	return s.save(id, r)
}

func terminalFact(e Event) (*p.LocalTurnTerminal, error) {
	var outcome struct {
		Kind    string `json:"kind"`
		Code    string `json:"code,omitempty"`
		Message string `json:"message,omitempty"`
	}
	var fields struct {
		Outcome json.RawMessage `json:"outcome"`
	}
	body, err := json.Marshal(e)
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(body, &fields); err != nil {
		return nil, err
	}
	if err := json.Unmarshal(fields.Outcome, &outcome); err != nil {
		return nil, err
	}
	if outcome.Kind == "" {
		return nil, errors.New("terminal outcome kind is required")
	}
	outcome.Kind = truncateUTF8(outcome.Kind, 64)
	outcome.Message = truncateUTF8(outcome.Message, 4096)
	outcome.Code = truncateUTF8(outcome.Code, 256)
	fact, err := json.Marshal(struct {
		Type        string `json:"type"`
		StreamEpoch string `json:"streamEpoch"`
		Seq         uint64 `json:"seq,omitempty"`
		Outcome     any    `json:"outcome"`
	}{"ended", e.StreamEpoch, e.Seq, outcome})
	if err != nil {
		return nil, err
	}
	return &p.LocalTurnTerminal{EventJson: string(fact)}, nil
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
