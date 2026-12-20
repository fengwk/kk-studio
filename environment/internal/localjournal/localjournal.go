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
	directoryName  = "local-turns"
	journalRecords = 128
	recordBudget   = 4 << 20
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
		if records > journalRecords {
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
		body, readErr := io.ReadAll(io.LimitReader(file, recordBudget+1))
		closeErr := file.Close()
		if err := errors.Join(readErr, closeErr); err != nil {
			return false, err
		}
		r, err := decodeRecord(body)
		if err != nil {
			return false, fmt.Errorf("local turn journal %s: %w", path, err)
		}
		if r.unconfirmed() {
			return true, nil
		}
	}
	return false, nil
}

// record mirrors the Local turn journal JSON written by internal/localagent.
// Unknown fields are rejected so a schema change fails closed instead of
// treating an unreadable record as confirmed exit.
type record struct {
	Authorization    *p.LocalLaunchAuthorization
	Cwd              string
	HeldTempEntries  []temp.ExecutionEntry `json:",omitempty"`
	Digest           [32]byte
	State            p.LocalTurnState
	NoStartEvidence  p.LocalNoStartEvidence `json:",omitempty"`
	Epoch            string
	Ack, Last, Floor uint64
	Events           [][]byte
	BodyBytes        int
	Requests         map[string]receipt
	Question         string
	Terminal         *p.LocalTurnTerminal
	Exit             *p.LocalTurnExit
	Expires          time.Time
}

type receipt struct {
	Digest          [32]byte
	Question        string                `json:",omitempty"`
	Result          string                `json:",omitempty"`
	Error           string                `json:",omitempty"`
	HeldTempEntries []temp.ExecutionEntry `json:",omitempty"`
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

func (r *record) unconfirmed() bool {
	return r.NoStartEvidence == p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED && (r.Exit == nil || !r.Exit.Confirmed)
}
