package update

import (
	"encoding/json/v2"
	"errors"
	"os"
	"path/filepath"
	"strings"
)

// ManagedPending covers the interval when another process owns update admission.
// A Unix rollback retains its transaction and verified stage until the next install.
func ManagedPending(dataDir string) bool {
	if dataDir == "" {
		return false
	}
	work := filepath.Join(dataDir, ".work")
	if _, err := os.Lstat(filepath.Join(work, "managed-upgrade")); !errors.Is(err, os.ErrNotExist) {
		return true
	}
	body, err := readBoundedFile(filepath.Join(work, "managed-transaction"), 257)
	if err != nil {
		return !errors.Is(err, os.ErrNotExist)
	}
	parts := strings.Split(strings.TrimSuffix(string(body), "\n"), "|")
	if len(parts) != 8 || parts[0] != "1" {
		return true
	}
	switch parts[1] {
	case "committed", "abandoned":
		return false
	case "rolled-back":
		record, ok := readManagedResult(filepath.Join(dataDir, "last-operation.json"))
		return !ok || record.OperationID != parts[6] || record.Result != "failed" || !record.rolledBack()
	default:
		return true
	}
}

type managedResult struct {
	OperationID string `json:"operationId"`
	Target      string `json:"targetVersion"`
	Type        string `json:"type"`
	Result      string `json:"result"`
	Phase       string `json:"phase"`
	Online      *bool  `json:"rollbackOnline"`
	ErrorCode   string `json:"errorCode"`
}

func readManagedResult(path string) (managedResult, bool) {
	var result managedResult
	data, err := readBoundedFile(path, 4097)
	if err != nil || len(data) > 4096 || json.Unmarshal(data, &result) != nil {
		return managedResult{}, false
	}
	return result, true
}

func (r managedResult) rolledBack() bool {
	return r.Phase == "rollback-online" || r.Phase == "rollback-offline" || r.Online != nil
}

// ManagedRollback returns the independently published terminal failure, without
// forwarding arbitrary installer text. The runtime may replay it after a restart.
func ManagedRollback(dataDir string) (Receipt, bool) {
	if dataDir == "" {
		return Receipt{}, false
	}
	result, ok := readManagedResult(filepath.Join(dataDir, "last-operation.json"))
	command := Command{OperationID: result.OperationID, TargetVersion: result.Target}
	if !ok || result.Type != "update" || result.Result != "failed" || (!result.rolledBack() && result.ErrorCode != "interrupted-before-publication") || ValidateCommand(command) != nil {
		return Receipt{}, false
	}
	message := "managed update failed; previous daemon online was not confirmed"
	if result.ErrorCode == "interrupted-before-publication" {
		message = "managed update was interrupted before the new daemon was published"
	} else if result.Phase == "rollback-online" || (result.Online != nil && *result.Online) {
		message = "managed update failed; previous daemon returned online"
	}
	return Receipt{Command: command, Phase: PhaseFailed, Message: message}, true
}
