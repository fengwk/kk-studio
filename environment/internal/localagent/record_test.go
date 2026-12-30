package localagent

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func writeRecord(t *testing.T, cardRoot string, fields map[string]any) string {
	t.Helper()
	dir := filepath.Join(cardRoot, "local-turns")
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	record := map[string]any{
		"Format": 1,
		"Authorization": map[string]any{
			"execution_id":       "9007199254740993",
			"control_id":         "9007199254740992",
			"daemon_instance_id": uuid.New(),
			"route_generation":   uuid.New(),
			"issued_at_millis":   time.Now().UnixMilli(),
		},
		"State":           2,
		"NoStartEvidence": 0,
		"Ack":             0,
		"Last":            0,
		"Floor":           0,
		"Events":          []any{},
		"Requests":        map[string]any{},
		"Expires":         time.Now().Add(time.Hour).UTC().Format(time.RFC3339Nano),
	}
	for key, value := range fields {
		record[key] = value
	}
	body, err := json.Marshal(record)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "9007199254740993.json")
	if err := native.WritePrivateFile(path, body); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestDecodeRecordRejectsInvalidJSON(t *testing.T) {
	for name, body := range map[string][]byte{
		"malformed":     []byte("{"),
		"unknown field": readRecord(t, map[string]any{"State": 5, "Exit": map[string]any{"confirmed": true}, "Unexpected": true}),
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := decodeRecord(body); err == nil {
				t.Fatal("invalid record was accepted")
			}
		})
	}
}

func TestJournalRejectsNoncanonicalIdentity(t *testing.T) {
	body := readRecord(t, nil)
	for _, value := range []string{`9007199254740993`, `"09007199254740993"`, `"9223372036854775808"`, `"0"`} {
		if _, err := decodeRecord(bytes.Replace(body, []byte(`"9007199254740993"`), []byte(value), 1)); err == nil {
			t.Errorf("accepted authorization identity %s", value)
		}
	}

	path := writeRecord(t, t.TempDir(), nil)
	dir := filepath.Dir(path)
	if err := os.Rename(path, filepath.Join(dir, "0"+filepath.Base(path))); err != nil {
		t.Fatal(err)
	}
	s, err := NewService(context.Background(), nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err == nil {
		s.StopAdmission()
		s.Wait()
		t.Fatal("accepted a noncanonical journal filename")
	}
}

func readRecord(t *testing.T, fields map[string]any) []byte {
	t.Helper()
	body, err := os.ReadFile(writeRecord(t, t.TempDir(), fields))
	if err != nil {
		t.Fatal(err)
	}
	return body
}

// Dispatch state is process-local; only the uncertainty it implies is persisted.
func TestReceiptInFlightIsNotPersisted(t *testing.T) {
	path := writeRecord(t, t.TempDir(), nil)
	body, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	r, err := decodeRecord(body)
	if err != nil {
		t.Fatal(err)
	}
	r.Requests["steer"] = requestReceipt{inFlight: true, Error: "DELIVERY_UNKNOWN"}
	body, err = json.Marshal(r)
	if err != nil {
		t.Fatal(err)
	}
	loaded, err := decodeRecord(body)
	if err != nil {
		t.Fatal(err)
	}
	if got := loaded.Requests["steer"]; got.inFlight || got.Error != "DELIVERY_UNKNOWN" {
		t.Fatalf("persisted receipt lost uncertainty or retained process state: %+v", got)
	}
}

func TestDecodeRecordRequiresCurrentFormat(t *testing.T) {
	for _, format := range []int{0, 2} {
		t.Run(strconv.Itoa(format), func(t *testing.T) {
			path := writeRecord(t, t.TempDir(), map[string]any{"Format": format})
			body, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := decodeRecord(body); err == nil {
				t.Fatalf("format %d was accepted", format)
			}
		})
	}
}
