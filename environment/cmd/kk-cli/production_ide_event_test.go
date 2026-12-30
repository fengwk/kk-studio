package main

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/ide"
)

func TestIDELeaseDeferralLogsReportedReason(t *testing.T) {
	var logs bytes.Buffer
	previous := slog.Default()
	defer slog.SetDefault(previous)
	slog.SetDefault(slog.New(slog.NewJSONHandler(&logs, nil)))

	logIDEEvent(ide.IdeServiceEvent{Kind: "process-exit"})
	if logs.Len() != 0 {
		t.Fatal("unexpected lease warning for process exit")
	}
	for _, reason := range []string{"ide data streams did not close before the cleanup budget", "dirty text snapshot was incomplete"} {
		logs.Reset()
		logIDEEvent(ide.IdeServiceEvent{Kind: "expiry-deferred", ViewID: "view-1", Message: reason})
		var entry map[string]string
		if err := json.Unmarshal(logs.Bytes(), &entry); err != nil {
			t.Fatal(err)
		}
		if entry["level"] != "WARN" || entry["msg"] != "IDE lease cleanup deferred" || entry["viewId"] != "view-1" || entry["reason"] != reason {
			t.Errorf("incorrect deferral warning: %v", entry)
		}
	}
}
