package localjournal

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
	dir := filepath.Join(cardRoot, directoryName)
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

func TestInUseJournalEvidence(t *testing.T) {
	cardRoot := t.TempDir()
	if inUse, err := InUse(cardRoot); err != nil || inUse {
		t.Fatalf("missing journal = %v, %v", inUse, err)
	}
	cases := []struct {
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
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			path := writeRecord(t, cardRoot, tc.fields)
			defer func() { _ = os.Remove(path) }()
			got, err := InUse(cardRoot)
			if err != nil || got != tc.want {
				t.Fatalf("InUse = %v, %v; want %v", got, err, tc.want)
			}
		})
	}
	confirmed := writeRecord(t, cardRoot, map[string]any{"State": 5, "Exit": map[string]any{"confirmed": true}})
	defer func() { _ = os.Remove(confirmed) }()
	active := writeRecord(t, cardRoot, map[string]any{"State": 2})
	defer func() { _ = os.Remove(active) }()
	if got, err := InUse(cardRoot); err != nil || !got {
		t.Fatalf("mixed journal = %v, %v; want true", got, err)
	}
}

func TestInUseFailsClosedOnInvalidJournal(t *testing.T) {
	cases := []struct {
		name  string
		setup func(t *testing.T, cardRoot string)
	}{
		{
			name: "malformed record",
			setup: func(t *testing.T, cardRoot string) {
				dir := filepath.Join(cardRoot, directoryName)
				if err := native.EnsurePrivateDirectory(dir); err != nil {
					t.Fatal(err)
				}
				if err := native.WritePrivateFile(filepath.Join(dir, uuid.New()+".json"), []byte("{")); err != nil {
					t.Fatal(err)
				}
			},
		},
		{
			name: "unknown field with confirmed exit",
			setup: func(t *testing.T, cardRoot string) {
				dir := filepath.Join(cardRoot, directoryName)
				if err := native.EnsurePrivateDirectory(dir); err != nil {
					t.Fatal(err)
				}
				body := []byte(`{"Authorization":{},"State":5,"Exit":{"confirmed":true},"Expires":"2099-01-01T00:00:00Z","Requests":{},"FutureField":1}`)
				if err := native.WritePrivateFile(filepath.Join(dir, uuid.New()+".json"), body); err != nil {
					t.Fatal(err)
				}
			},
		},
		{
			name: "non-directory journal",
			setup: func(t *testing.T, cardRoot string) {
				if err := os.WriteFile(filepath.Join(cardRoot, directoryName), []byte("not a directory"), 0o600); err != nil {
					t.Fatal(err)
				}
			},
		},
		{
			name: "invalid record name",
			setup: func(t *testing.T, cardRoot string) {
				dir := filepath.Join(cardRoot, directoryName)
				if err := native.EnsurePrivateDirectory(dir); err != nil {
					t.Fatal(err)
				}
				if err := native.WritePrivateFile(filepath.Join(dir, "not-an-id.json"), []byte("{}")); err != nil {
					t.Fatal(err)
				}
			},
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cardRoot := t.TempDir()
			tc.setup(t, cardRoot)
			if inUse, err := InUse(cardRoot); err == nil || inUse {
				t.Fatalf("InUse = %v, %v; want error", inUse, err)
			}
		})
	}
	if _, err := InUse("relative"); err == nil {
		t.Fatal("relative card root was accepted")
	}
}

// Dispatch state is process-local even though receipts are now shared types.
func TestReceiptInFlightIsNotPersisted(t *testing.T) {
	path := writeRecord(t, t.TempDir(), nil)
	body, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	r, err := DecodeRecord(body)
	if err != nil {
		t.Fatal(err)
	}
	r.Requests["steer"] = Receipt{InFlight: true, Error: "DELIVERY_UNKNOWN"}
	body, err = json.Marshal(r)
	if err != nil {
		t.Fatal(err)
	}
	loaded, err := DecodeRecord(body)
	if err != nil {
		t.Fatal(err)
	}
	if got := loaded.Requests["steer"]; got.InFlight || got.Error != "DELIVERY_UNKNOWN" {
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
			if _, err := DecodeRecord(body); err == nil {
				t.Fatalf("format %d was accepted", format)
			}
		})
	}
}
