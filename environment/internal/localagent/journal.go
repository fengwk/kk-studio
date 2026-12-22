package localagent

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

// Capacity is reserved for identity and receipts. Only event bodies can be
// trimmed before expiry; hitting the record limit rejects new admissions.
const (
	launchWindow = 5 * time.Minute
	// Studio stamps issuedAt from its database clock; deployments keep that
	// clock and the Daemon clock within 10 seconds of each other.
	launchClockSkew = 10 * time.Second
	journalWindow   = 24 * time.Hour
	bodyBudget      = 1 << 20
	requestBudget   = 32
)

func (s *Service) file(id string) string { return filepath.Join(s.dir, id+".json") }

func (s *Service) load() error {
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if !strings.HasSuffix(entry.Name(), ".json") {
			continue
		}
		id := strings.TrimSuffix(entry.Name(), ".json")
		if !canonicalID(id) || len(s.records) == localjournal.Records {
			return errors.New("invalid local turn journal inventory")
		}
		f := s.file(id)
		if err := native.VerifyPrivateFile(f); err != nil {
			return err
		}
		file, err := os.Open(f)
		if err != nil {
			return err
		}
		body, err := io.ReadAll(io.LimitReader(file, localjournal.RecordBudget+1))
		err = errors.Join(err, file.Close())
		if err != nil {
			return err
		}
		r, err := localjournal.DecodeRecord(body)
		if err != nil {
			legacy := new(localjournal.Record)
			if json.Unmarshal(body, legacy) != nil || legacy.Format != 0 || legacy.Authorization == nil || legacy.Expires.IsZero() || legacy.Requests == nil {
				return fmt.Errorf("local turn journal %s: %w", f, err)
			}
			r = legacy
		}
		if r.Format != 2 {
			if !r.Unconfirmed() {
				if err := os.Remove(f); err != nil {
					return err
				}
				continue
			}
			r.State = unknown
			r.Events = nil
			r.BodyBytes = 0
			r.Floor = r.Last
			r.Persisted = r.Last
			r.Format = 2
			s.records[id] = r
			if !s.save(id, r) {
				return s.failed
			}
		} else if err := r.LoadEvents(s.dir, id); err != nil {
			return err
		}
		s.records[id] = r
	}
	for _, entry := range entries {
		parts := strings.Split(entry.Name(), ".events.")
		if len(parts) != 2 || !canonicalID(parts[0]) {
			continue
		}
		segment, parseErr := strconv.ParseUint(parts[1], 10, 64)
		if parseErr != nil {
			return errors.New("invalid event segment name")
		}
		record := s.records[parts[0]]
		if record == nil || segment < record.Floor/localjournal.EventSegmentFrames || record.Last == 0 || segment > (record.Last-1)/localjournal.EventSegmentFrames {
			path := filepath.Join(s.dir, entry.Name())
			if err := native.VerifyPrivateFile(path); err != nil {
				return err
			}
			if err := os.Remove(path); err != nil {
				return err
			}
		}
	}
	s.prune(s.admissionNow())
	if s.failed != nil {
		return s.failed
	}
	return s.recoverHolds()
}

// Called under the service lock. Once persistence is uncertain, further
// admission, ACK and stream delivery fail closed until the daemon restarts.
func (s *Service) save(id string, r *localjournal.Record) bool {
	if s.failed != nil {
		return false
	}
	r.AfterWrite = s.journalCheckpoint
	err := r.AppendEvents(s.dir, id)
	r.Format = 2
	metadata := *r
	metadata.Events = nil
	body, marshalErr := json.Marshal(&metadata)
	err = errors.Join(err, marshalErr)
	if err == nil && len(body) > localjournal.RecordBudget {
		err = errors.New("local turn journal record exceeds budget")
	}
	if err == nil {
		err = native.WritePrivateFile(s.file(id), body)
	}
	if err == nil && s.journalCheckpoint != nil {
		err = s.journalCheckpoint("metadata-published")
	}
	if err == nil {
		err = r.RemoveObsolete(s.dir, id)
	}
	if err == nil && s.journalCheckpoint != nil {
		err = s.journalCheckpoint("segments-removed")
	}
	if err != nil {
		s.failed = fmt.Errorf("save local turn journal %s: %w", s.file(id), err)
		s.notify()
		return false
	}
	s.notify()
	return true
}

func (s *Service) notify() {
	close(s.changed)
	s.changed = make(chan struct{})
}

func (s *Service) prune(now time.Time) {
	for id, r := range s.records {
		if s.live[id] != nil || now.Before(r.Expires) {
			continue
		}
		if err := os.Remove(s.file(id)); err != nil {
			s.failed = err
			s.notify()
			return
		}
		events, err := filepath.Glob(filepath.Join(s.dir, id+".events.*"))
		if err == nil {
			for _, path := range events {
				if err = native.VerifyPrivateFile(path); err != nil {
					break
				}
				if err = os.Remove(path); err != nil {
					break
				}
			}
		}
		if err != nil {
			s.failed = err
			s.notify()
			return
		}
		s.releaseHoldsLocked(id)
		delete(s.records, id)
		s.notify()
	}
}
