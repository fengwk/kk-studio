package localagent

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

// Capacity is reserved for identity and receipts. Only event bodies can be
// trimmed before expiry; hitting the record limit rejects new admissions.
const (
	launchWindow = 5 * time.Minute
	// Studio stamps issuedAt from its database clock; deployments keep that
	// clock and the Daemon clock within 10 seconds of each other.
	launchClockSkew = 10 * time.Second
	journalWindow   = 24 * time.Hour
	journalRecords  = 128
	bodyBudget      = 1 << 20
	requestBudget   = 32
	recordBudget    = 4 << 20
)

type receipt struct {
	Digest          [32]byte
	Question        string                `json:",omitempty"`
	Result          string                `json:",omitempty"`
	Error           string                `json:",omitempty"`
	HeldTempEntries []temp.ExecutionEntry `json:",omitempty"`
	inFlight        bool                  // process-local; a persisted dispatch intent means unknown after restart
}

type record struct {
	Authorization    *p.LocalLaunchAuthorization
	Cwd              string
	HeldTempEntries  []temp.ExecutionEntry `json:",omitempty"`
	Digest           [32]byte
	State            p.LocalTurnState
	NoStartEvidence  p.LocalNoStartEvidence `json:",omitempty"`
	Epoch            string
	Ack, Last, Floor uint64
	Events           [][]byte // protobuf AgentTurnEvent; JSON encodes each as base64
	BodyBytes        int
	Requests         map[string]receipt
	Question         string
	Terminal         *p.LocalTurnTerminal
	Exit             *p.LocalTurnExit
	Expires          time.Time
}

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
		if !canonicalID(id) || len(s.records) == journalRecords {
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
		s.records[id] = r
	}
	s.prune(s.admissionNow())
	if s.failed != nil {
		return s.failed
	}
	return s.recoverHolds()
}

func decodeRecord(body []byte) (*record, error) {
	if len(body) > recordBudget {
		return nil, errors.New("record exceeds budget")
	}
	r := new(record)
	d := json.NewDecoder(bytes.NewReader(body))
	d.DisallowUnknownFields()
	if err := d.Decode(r); err != nil {
		return nil, err
	}
	if err := d.Decode(new(json.RawMessage)); err != io.EOF {
		return nil, errors.New("unexpected data after record")
	}
	if r.Authorization == nil || r.Expires.IsZero() || r.Requests == nil || r.Ack > r.Floor || r.Floor > r.Last || uint64(len(r.Events)) != r.Last-r.Floor || !r.validHolds() {
		return nil, errors.New("invalid record")
	}
	return r, nil
}

func validKeys(keys []temp.ExecutionEntry) bool {
	seen := make(map[string]bool, len(keys))
	for _, key := range keys {
		if !key.Valid() || seen[key.EntryID] {
			return false
		}
		seen[key.EntryID] = true
	}
	return true
}

func (r *record) hasHolds() bool {
	if len(r.HeldTempEntries) != 0 {
		return true
	}
	for _, req := range r.Requests {
		if len(req.HeldTempEntries) != 0 {
			return true
		}
	}
	return false
}

func (r *record) validHolds() bool {
	if r.hasHolds() && (!filepath.IsAbs(r.Cwd) || strings.ContainsRune(r.Cwd, 0) || r.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED || r.Exit.GetConfirmed()) {
		return false
	}
	for _, req := range r.Requests {
		if !validKeys(req.HeldTempEntries) || (len(req.HeldTempEntries) != 0 && (req.Question != "" || (req.Error != "" && req.Error != "DELIVERY_UNKNOWN"))) {
			return false
		}
	}
	return validKeys(r.HeldTempEntries)
}

func (r *record) clearHolds() {
	r.HeldTempEntries = nil
	for id, req := range r.Requests {
		req.HeldTempEntries = nil
		r.Requests[id] = req
	}
}

// unconfirmed reports whether the record still owns an active or unconfirmed
// process scope. No-start evidence and confirmed exits release the turn.
func (r *record) unconfirmed() bool {
	return r.NoStartEvidence == p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED && (r.Exit == nil || !r.Exit.Confirmed)
}

// Called under the service lock. Once persistence is uncertain, further
// admission, ACK and stream delivery fail closed until the daemon restarts.
func (s *Service) save(id string, r *record) bool {
	if s.failed != nil {
		return false
	}
	body, err := json.Marshal(r)
	if err == nil && len(body) > recordBudget {
		err = errors.New("local turn journal record exceeds budget")
	}
	if err == nil {
		err = native.WritePrivateFile(s.file(id), body)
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
		s.releaseHoldsLocked(id)
		delete(s.records, id)
		s.notify()
	}
}

func (r *record) trim(cursor uint64) {
	for r.Floor < cursor {
		r.BodyBytes -= len(r.Events[0])
		r.Events[0] = nil
		r.Events = r.Events[1:]
		r.Floor++
	}
}
