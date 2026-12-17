//go:build windows

// Windows access control does not honor the permission bits used for the copied record,
// so the command must fail closed instead of publishing a copy it cannot restrict.
package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"testing"
)

func runWindowsRecovery(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	var stdout, stderr bytes.Buffer
	handled, code := runMaintenance(context.Background(), args, &stdout, &stderr)
	if !handled {
		t.Fatalf("maintenance dispatcher did not handle arguments %q", args)
	}
	return code, stdout.String(), stderr.String()
}

// Export refuses to run on Windows, leaving no copy and reaching no record reader.
func TestIDERecoveryExportFailsClosedOnWindows(t *testing.T) {
	output := filepath.Join(t.TempDir(), "export.json")
	code, stdout, stderr := runWindowsRecovery(t, "ide-recovery", "export", "123e4567-e89b-42d3-a456-426614174000", output, "--data-dir", t.TempDir())
	if code != 1 || stdout != "" || stderr != "IDE recovery export failed: owner-only output permissions cannot be enforced on Windows\n" {
		t.Fatalf("code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
	if _, err := os.Stat(output); !os.IsNotExist(err) {
		t.Fatalf("refused export left output behind: %v", err)
	}
}

// Archive must also fail before creating a copy or acquiring a lock on Windows.
func TestIDERecoveryArchiveFailsClosedOnWindows(t *testing.T) {
	output := filepath.Join(t.TempDir(), "archive.json")
	code, stdout, stderr := runWindowsRecovery(t, "ide-recovery", "archive", "123e4567-e89b-42d3-a456-426614174000", output, "--data-dir", t.TempDir())
	if code != 1 || stdout != "" || stderr != "IDE recovery archive failed: archive is supported only on Linux/macOS\n" {
		t.Fatalf("code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
	if _, err := os.Stat(output); !os.IsNotExist(err) {
		t.Fatalf("refused archive left output behind: %v", err)
	}
}

// Listing and argument validation stay available so operators can inspect a host.
func TestIDERecoveryRemainingCommandsOnWindows(t *testing.T) {
	if code, _, stderr := runWindowsRecovery(t, "ide-recovery", "list", "--data-dir", t.TempDir()); code != 0 || stderr != "" {
		t.Fatalf("list code=%d stderr=%q", code, stderr)
	}
	if code, _, stderr := runWindowsRecovery(t, "ide-recovery", "export", "view"); code != 1 || stderr != ideRecoveryUsage {
		t.Fatalf("usage code=%d stderr=%q", code, stderr)
	}
}
