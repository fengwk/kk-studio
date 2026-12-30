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

	"google.golang.org/protobuf/proto"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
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

func (s *Service) file(id int64) string {
	return filepath.Join(s.dir, strconv.FormatInt(id, 10)+".json")
}

func (s *Service) load() error {
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if !strings.HasSuffix(entry.Name(), ".json") {
			continue
		}
		id, parseErr := id.Parse(strings.TrimSuffix(entry.Name(), ".json"))
		if parseErr != nil || len(s.records) == maxRecords {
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
		body, err := io.ReadAll(io.LimitReader(file, recordBudget+1))
		err = errors.Join(err, file.Close())
		if err != nil {
			return err
		}
		r, err := decodeRecord(body)
		if err != nil {
			return fmt.Errorf("local turn journal %s: %w", f, err)
		}
		if err := r.loadEvents(s.dir, id); err != nil {
			return err
		}
		for i, data := range r.Events {
			var event p.AgentTurnEvent
			if proto.Unmarshal(data, &event) != nil || event.RunId != id || event.StreamEpoch != r.Epoch || event.Cursor != r.Floor+uint64(i)+1 {
				r.discardEvents()
				break
			}
		}
		s.records[id] = r
	}
	for _, entry := range entries {
		parts := strings.Split(entry.Name(), ".events.")
		if len(parts) != 2 {
			continue
		}
		runID, parseErr := id.Parse(parts[0])
		if parseErr != nil {
			continue
		}
		segment, parseErr := strconv.ParseUint(parts[1], 10, 64)
		if parseErr != nil || fmt.Sprintf("%020d", segment) != parts[1] {
			return errors.New("invalid event segment name")
		}
		record := s.records[runID]
		// An empty range may still have unpublished bytes at Last+1. Remove
		// even the partial final segment before recovery appends at that cursor.
		if record == nil || record.Floor == record.Last || segment < record.Floor/eventSegmentFrames || segment > (record.Last-1)/eventSegmentFrames {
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
func (s *Service) save(id int64, r *journalRecord) bool {
	if s.failed != nil {
		return false
	}
	r.afterWrite = s.journalCheckpoint
	err := r.appendEvents(s.dir, id)
	r.Format = 1
	metadata := *r
	metadata.Events = nil
	body, marshalErr := json.Marshal(&metadata)
	err = errors.Join(err, marshalErr)
	if err == nil && len(body) > recordBudget {
		err = errors.New("local turn journal record exceeds budget")
	}
	if err == nil {
		err = native.WritePrivateFile(s.file(id), body)
	}
	if err == nil && s.journalCheckpoint != nil {
		err = s.journalCheckpoint("metadata-published")
	}
	if err == nil {
		err = r.removeObsolete(s.dir, id)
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
		events, err := filepath.Glob(filepath.Join(s.dir, strconv.FormatInt(id, 10)+".events.*"))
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
