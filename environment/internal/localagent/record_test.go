package localagent

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"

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
			"execution_id":       uuid.New(),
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
	path := filepath.Join(dir, uuid.New()+".json")
	if err := native.WritePrivateFile(path, body); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestUnconfirmedRecordEvidence(t *testing.T) {
	for _, tc := range []struct {
		name   string
		fields map[string]any
		want   bool
	}{
		{name: "accepted", fields: map[string]any{"State": 2}, want: true},
		{name: "running", fields: map[string]any{"State": 3}, want: true},
		{name: "unconfirmed exit", fields: map[string]any{"State": 4, "Exit": map[string]any{"confirmed": false}}, want: true},
		{name: "confirmed exit", fields: map[string]any{"State": 5, "Exit": map[string]any{"confirmed": true}}, want: false},
		{name: "sealed", fields: map[string]any{"State": 1, "NoStartEvidence": 2}, want: false},
		{name: "definitive rejection", fields: map[string]any{"State": 1, "NoStartEvidence": 1}, want: false},
		{name: "pre-process failure", fields: map[string]any{"State": 1, "NoStartEvidence": 3}, want: false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r, err := decodeRecord(readRecord(t, tc.fields))
			if err != nil || r.unconfirmed() != tc.want {
				t.Fatalf("record = %+v, %v; want unconfirmed %v", r, err, tc.want)
			}
		})
	}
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
