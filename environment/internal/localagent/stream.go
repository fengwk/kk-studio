package localagent

import (
	"context"
	"errors"
	"io"

	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

var ErrJournalGap = errors.New("local turn stream identity or cursor is unavailable")

// Subscription holds an immutable source identity, not a lease on the journal.
// A slow consumer is refused at the first gap rather than skipping to the tail.
type Subscription struct {
	service *Service
	id      string
	record  *localjournal.Record
}

func (s *Service) Subscribe(open *p.AgentTurnOpen) (*Subscription, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	r := s.records[open.TurnId]
	if s.failed != nil || r == nil || r.Authorization.ExecutionId != open.ExecutionId || r.Epoch == "" || r.Epoch != open.StreamEpoch || open.CommittedCursor < r.Floor || open.CommittedCursor > r.Last {
		return nil, ErrJournalGap
	}
	return &Subscription{s, open.TurnId, r}, nil
}

func (sub *Subscription) Next(ctx context.Context, cursor uint64) ([]byte, error) {
	s, r := sub.service, sub.record
	for {
		s.mu.Lock()
		switch {
		case s.failed != nil || s.records[sub.id] != r || cursor < r.Floor || cursor > r.Last:
			s.mu.Unlock()
			return nil, ErrJournalGap
		case cursor < r.Last:
			data := r.Events[cursor-r.Floor]
			s.mu.Unlock()
			return data, nil
		case s.live[sub.id] == nil:
			s.mu.Unlock()
			return nil, io.EOF
		}
		changed := s.changed
		s.mu.Unlock()
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-changed:
		}
	}
}

func (sub *Subscription) Ack(ack *p.AgentTurnAck, sent uint64) error {
	s, r := sub.service, sub.record
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed != nil || s.records[sub.id] != r || ack.TurnId != sub.id || ack.StreamEpoch != r.Epoch || ack.CommittedCursor > sent || ack.CommittedCursor > r.Last {
		return ErrJournalGap
	}
	if ack.CommittedCursor <= r.Ack {
		return nil
	}
	r.Ack = ack.CommittedCursor
	if r.Ack > r.Floor {
		r.Trim(r.Ack)
	}
	if !s.save(sub.id, r) {
		return ErrJournalGap
	}
	return nil
}
