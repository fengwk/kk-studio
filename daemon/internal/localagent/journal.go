package localagent

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/native"
	p "github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// Capacity is reserved for identity and receipts. Only event bodies can be
// trimmed before expiry; hitting the record limit rejects new admissions.
const (
	launchWindow   = 5 * time.Minute
	journalWindow  = 24 * time.Hour
	journalRecords = 128
	bodyBudget     = 1 << 20
	requestBudget  = 32
	recordBudget   = 4 << 20
)

type receipt struct {
	Digest      [32]byte
	Pending     string                  `json:",omitempty"`
	Question    string                  `json:",omitempty"`
	Result      string                  `json:",omitempty"`
	Error       string                  `json:",omitempty"`
	TempEntries []*p.LocalTempReference `json:",omitempty"`
	inFlight    bool                    // only in this process; after restart persisted pending means unknown
}

type record struct {
	Authorization     *p.LocalLaunchAuthorization
	Cwd               string
	HeldTempEntries   []*p.LocalTempReference `json:",omitempty"`
	TempHoldsRecorded bool                    `json:",omitempty"`
	Digest            [32]byte
	Plan              *p.LocalTurnPlan `json:",omitempty"`
	State             p.LocalTurnState
	NoStartEvidence   p.LocalNoStartEvidence `json:",omitempty"`
	Epoch             string
	Ack, Last, Floor  uint64
	Events            [][]byte // protobuf AgentTurnEvent; JSON encodes each as base64
	BodyBytes         int
	Requests          map[string]receipt
	Question          string
	Terminal          *p.LocalTurnTerminal
	Exit              *p.LocalTurnExit
	Expires           time.Time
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
		r := new(record)
		if len(body) > recordBudget || json.Unmarshal(body, r) != nil || r.Authorization == nil || r.Expires.IsZero() || r.Requests == nil || r.Ack > r.Floor || r.Floor > r.Last || uint64(len(r.Events)) != r.Last-r.Floor {
			return errors.New("invalid local turn journal record")
		}
		if r.Cwd == "" && r.Plan != nil {
			r.Cwd = r.Plan.Cwd
		}
		s.records[id] = r
	}
	s.prune(s.admissionNow())
	if s.failed != nil {
		return s.failed
	}
	return s.recoverHolds()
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
		s.failed = err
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
