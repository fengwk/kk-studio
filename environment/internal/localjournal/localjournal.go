// Package localjournal defines the Local turn journal format and its event segments.
package localjournal

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"path/filepath"
	"strings"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

const (
	Records      = 128
	RecordBudget = 4 << 20
)

type Receipt struct {
	Digest          [32]byte
	Question        string                `json:",omitempty"`
	Result          string                `json:",omitempty"`
	Error           string                `json:",omitempty"`
	HeldTempEntries []temp.ExecutionEntry `json:",omitempty"`
	InFlight        bool                  `json:"-"` // process-local; a persisted dispatch intent means unknown after restart
}

type Record struct {
	AfterWrite                 func(string) error `json:"-"`
	Format                     int
	Persisted, RemovedSegments uint64 `json:"-"`
	BackpressureUsed           bool   `json:"-"`
	BackpressureAck            uint64 `json:"-"`
	Authorization              *p.LocalLaunchAuthorization
	Cwd                        string
	HeldTempEntries            []temp.ExecutionEntry `json:",omitempty"`
	Digest                     [32]byte
	State                      p.LocalTurnState
	NoStartEvidence            p.LocalNoStartEvidence `json:",omitempty"`
	Epoch                      string
	Ack, Last, Floor           uint64
	Events                     [][]byte `json:",omitempty"` // protobuf AgentTurnEvent; JSON encodes each as base64
	BodyBytes                  int
	Requests                   map[string]Receipt
	Question                   string
	Terminal                   *p.LocalTurnTerminal
	Exit                       *p.LocalTurnExit
	Expires                    time.Time
}

func DecodeRecord(body []byte) (*Record, error) {
	if len(body) > RecordBudget {
		return nil, errors.New("record exceeds budget")
	}
	r := new(Record)
	d := json.NewDecoder(bytes.NewReader(body))
	d.DisallowUnknownFields()
	if err := d.Decode(r); err != nil {
		return nil, err
	}
	if err := d.Decode(new(json.RawMessage)); err != io.EOF {
		return nil, errors.New("unexpected data after record")
	}
	if r.Format != 1 || r.Authorization == nil || r.Expires.IsZero() || r.Requests == nil || r.Ack > r.Floor || r.Floor > r.Last || !r.validHolds() {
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

func (r *Record) HasHolds() bool {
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

func (r *Record) validHolds() bool {
	if r.HasHolds() && (!filepath.IsAbs(r.Cwd) || strings.ContainsRune(r.Cwd, 0) || r.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED || r.Exit.GetConfirmed()) {
		return false
	}
	for _, req := range r.Requests {
		if !validKeys(req.HeldTempEntries) || (len(req.HeldTempEntries) != 0 && (req.Question != "" || (req.Error != "" && req.Error != "DELIVERY_UNKNOWN"))) {
			return false
		}
	}
	return validKeys(r.HeldTempEntries)
}

func (r *Record) ClearHolds() {
	r.HeldTempEntries = nil
	for id, req := range r.Requests {
		req.HeldTempEntries = nil
		r.Requests[id] = req
	}
}

// Unconfirmed reports whether the record still owns an active or unconfirmed
// process scope. No-start evidence and confirmed exits release the turn.
func (r *Record) Unconfirmed() bool {
	return r.NoStartEvidence == p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED && (r.Exit == nil || !r.Exit.Confirmed)
}

func (r *Record) Trim(cursor uint64) {
	for r.Floor < cursor {
		r.BodyBytes -= len(r.Events[0])
		r.Events[0] = nil
		r.Events = r.Events[1:]
		r.Floor++
	}
}
