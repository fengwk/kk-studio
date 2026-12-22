// Package localjournal reads the Local turn journal to detect process scopes
// that are still active or have not confirmed exit.
package localjournal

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
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	directoryName = "local-turns"
	Records       = 128
	RecordBudget  = 4 << 20
)

// InUse reports whether the environment card has a Local turn whose process
// scope is active or has not confirmed exit. Reading the retained journal
// files lets CLI mutations and daemon admissions share the same evidence,
// including across restarts.
func InUse(cardRoot string) (bool, error) {
	if cardRoot == "" || strings.ContainsRune(cardRoot, 0) || !filepath.IsAbs(cardRoot) {
		return false, errors.New("card root must be an absolute path")
	}
	dir := filepath.Join(filepath.Clean(cardRoot), directoryName)
	info, err := os.Lstat(dir)
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return false, errors.New("local turn journal path is not a real directory")
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return false, err
	}
	records := 0
	for _, entry := range entries {
		if !strings.HasSuffix(entry.Name(), ".json") {
			continue
		}
		id := strings.TrimSuffix(entry.Name(), ".json")
		if !uuid.Canonical(id) {
			return false, errors.New("invalid local turn journal inventory")
		}
		records++
		if records > Records {
			return false, errors.New("invalid local turn journal inventory")
		}
		path := filepath.Join(dir, entry.Name())
		if err := native.VerifyPrivateFile(path); err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			return false, err
		}
		file, err := os.Open(path)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			return false, err
		}
		body, readErr := io.ReadAll(io.LimitReader(file, RecordBudget+1))
		closeErr := file.Close()
		if err := errors.Join(readErr, closeErr); err != nil {
			return false, err
		}
		r, err := DecodeRecord(body)
		if err != nil {
			return false, fmt.Errorf("local turn journal %s: %w", path, err)
		}
		if r.Unconfirmed() {
			return true, nil
		}
	}
	return false, nil
}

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
	if r.Authorization == nil || r.Expires.IsZero() || r.Requests == nil || r.Ack > r.Floor || r.Floor > r.Last || (r.Format != 2 && uint64(len(r.Events)) != r.Last-r.Floor) || !r.validHolds() {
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
