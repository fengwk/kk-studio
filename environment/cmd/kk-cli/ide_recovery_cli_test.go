//go:build !windows

// POSIX permission bits back the owner-only export guarantee, so these cases run only
// where that guarantee is enforceable.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/ide"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	recoveryViewA      = "123e4567-e89b-42d3-a456-426614174000"
	recoveryViewB      = "223e4567-e89b-42d3-a456-426614174001"
	recoveryDraft      = "synthetic unsaved draft line"
	recoveryPriorDraft = "synthetic previous draft line"
)

// writePrior stores the previous record a view keeps beside its canonical one.
func writePrior(t *testing.T, cfg config.DaemonConfig, backup ide.RecoveryBackup) {
	t.Helper()
	data, err := json.Marshal(backup)
	if err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(ideRecoveryDirectory(cfg), "."+backup.ViewID+".prior"), string(data)+"\n")
}

// seedRecovery writes synthetic records under a fresh data directory.
func seedRecovery(t *testing.T, backups ...ide.RecoveryBackup) string {
	t.Helper()
	dataDir := t.TempDir()
	cfg := config.DaemonConfig{DataDir: dataDir}
	if err := os.MkdirAll(ideRecoveryDirectory(cfg), 0o700); err != nil {
		t.Fatal(err)
	}
	for _, backup := range backups {
		backup.CreatedAt = "2025-02-03T04:05:06Z"
		if backup.Documents == nil {
			backup.Documents = []ide.RecoveryDocument{}
		}
		if backup.BindingEpoch == "" {
			backup.BindingEpoch = "7"
		}
		if backup.Directory == "" {
			backup.Directory = filepath.Join(dataDir, "work")
		}
		if _, err := ide.WriteRecoveryBackup(cfg, backup, ideRecoveryQuota); err != nil {
			t.Fatalf("seed recovery backup: %v", err)
		}
	}
	return dataDir
}

func seededBackup(viewID string, complete bool) ide.RecoveryBackup {
	return ide.RecoveryBackup{
		ViewID:    viewID,
		Complete:  complete,
		Documents: []ide.RecoveryDocument{{Path: "/workspace/draft.txt", Text: recoveryDraft}},
	}
}

func runRecovery(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	var stdout bytes.Buffer
	if err := run(context.Background(), args, &stdout, nil); err != nil {
		return 1, stdout.String(), err.Error() + "\n"
	}
	return 0, stdout.String(), ""
}

// Listing reports only safe metadata, including on-disk size, ordered by view id.
func TestIDERecoveryListMetadata(t *testing.T) {
	dataDir := seedRecovery(t, seededBackup(recoveryViewB, false), seededBackup(recoveryViewA, true))
	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir)
	if code != 0 || stderr != "" {
		t.Fatalf("code=%d stderr=%q", code, stderr)
	}
	if strings.Contains(stdout, recoveryDraft) || strings.Contains(stdout, "draft.txt") || strings.Contains(stdout, dataDir) {
		t.Fatalf("listing leaked draft content: %q", stdout)
	}
	var listing struct {
		Backups []ideRecoveryEntry `json:"backups"`
	}
	if err := json.Unmarshal([]byte(stdout), &listing); err != nil {
		t.Fatalf("listing is not JSON: %v in %q", err, stdout)
	}
	if len(listing.Backups) != 2 || listing.Backups[0].ViewID != recoveryViewA || listing.Backups[1].ViewID != recoveryViewB {
		t.Fatalf("listing = %#v", listing.Backups)
	}
	path := filepath.Join(ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir}), recoveryViewA+".json")
	wantBytes := int64(len(readFile(t, path)))
	if got := listing.Backups[0]; got.Complete == nil || !*got.Complete || got.CreatedAt != "2025-02-03T04:05:06Z" || got.Bytes == nil || *got.Bytes != wantBytes {
		t.Fatalf("complete entry = %#v", got)
	}
	if got := listing.Backups[1]; got.Complete == nil || *got.Complete {
		t.Fatalf("incomplete entry = %#v", got)
	}
}

func TestIDERecoveryListDefaultQuotaBoundary(t *testing.T) {
	const quota = 16 << 20 // Default recovery budget in docs/server/ide/spec.md.
	backup := seededBackup(recoveryViewA, true)
	backup.BindingEpoch = "7"
	backup.CreatedAt = "2025-02-03T04:05:06Z"
	backup.Directory = "/workspace"
	data, err := json.Marshal(backup)
	if err != nil {
		t.Fatal(err)
	}
	for _, size := range []int{quota, quota + 1} {
		cfg := config.DaemonConfig{DataDir: t.TempDir()}
		// The IDE writer adds a trailing newline. Allow the extra byte only to seed the oversized record.
		backup.Documents[0].Text = recoveryDraft + strings.Repeat("x", size-len(data)-1)
		if n, err := ide.WriteRecoveryBackup(cfg, backup, int64(size)); err != nil || n != int64(size) {
			t.Fatalf("write %d bytes: got %d, %v", size, n, err)
		}
		code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", cfg.DataDir)
		var listing struct {
			Backups []ideRecoveryEntry `json:"backups"`
		}
		if code != 0 || stderr != "" || strings.Contains(stdout, recoveryDraft) || json.Unmarshal([]byte(stdout), &listing) != nil || len(listing.Backups) != 1 {
			t.Fatalf("invalid listing for %d bytes: code=%d stderr=%q", size, code, stderr)
		}
		got := listing.Backups[0]
		if got.ViewID != recoveryViewA || got.Bytes == nil || *got.Bytes != int64(size) {
			t.Fatalf("metadata for %d bytes = %#v", size, got)
		}
		if size == quota {
			if got.Complete == nil || !*got.Complete || got.Problem != "" {
				t.Fatalf("at quota = %#v", got)
			}
		} else if got.Complete != nil || got.CreatedAt != "" || !strings.Contains(got.Problem, "exceeds the configured quota") {
			t.Fatalf("over quota = %#v", got)
		}
	}
}

// A missing recovery directory and unreadable records stay non-fatal, path-free reports.
func TestIDERecoveryListDegradedRecords(t *testing.T) {
	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", t.TempDir())
	if code != 0 || stderr != "" || strings.TrimSpace(stdout) != "{\n  \"backups\": []\n}" {
		t.Fatalf("empty listing code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}

	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	directory := ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir})
	writeFile(t, filepath.Join(directory, recoveryViewB+".json"), "{")
	writeFile(t, filepath.Join(directory, "unrelated.json"), "{}")
	writeFile(t, filepath.Join(directory, "notes.txt"), "ignore me")
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir)
	if code != 0 || stderr != "" {
		t.Fatalf("code=%d stderr=%q", code, stderr)
	}
	var listing struct {
		Backups []ideRecoveryEntry `json:"backups"`
	}
	if err := json.Unmarshal([]byte(stdout), &listing); err != nil {
		t.Fatalf("listing is not JSON: %v in %q", err, stdout)
	}
	if len(listing.Backups) != 2 || listing.Backups[0].ViewID != recoveryViewA || listing.Backups[0].Problem != "" || listing.Backups[1].Problem != "recovery backup is corrupt" {
		t.Fatalf("listing = %#v", listing.Backups)
	}

	if err := os.RemoveAll(directory); err != nil {
		t.Fatal(err)
	}
	writeFile(t, directory, "not a directory")
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir)
	if code != 1 || stdout != "" || stderr != "IDE recovery list failed: recovery directory is unreadable: ENOTDIR\n" {
		t.Fatalf("unreadable listing code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
}

// Export copies the validated record to a new owner-only file and leaves the original intact.
func TestIDERecoveryExportWritesOwnerOnlyCopy(t *testing.T) {
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	original := readFile(t, filepath.Join(ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir}), recoveryViewA+".json"))
	output := filepath.Join(t.TempDir(), "export.json")
	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewA, "--output", output, "--data-dir", dataDir)
	if code != 0 || stderr != "" {
		t.Fatalf("code=%d stderr=%q", code, stderr)
	}
	if want := "Exported IDE recovery backup " + recoveryViewA + " (complete) to " + output + "\n"; stdout != want {
		t.Fatalf("stdout = %q, want %q", stdout, want)
	}
	var backup ide.RecoveryBackup
	if err := json.Unmarshal(readFile(t, output), &backup); err != nil {
		t.Fatalf("exported copy is not a backup: %v", err)
	}
	if backup.ViewID != recoveryViewA || !backup.Complete || len(backup.Documents) != 1 || backup.Documents[0].Text != recoveryDraft {
		t.Fatalf("exported copy = %#v", backup)
	}
	info, err := os.Stat(output)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("exported mode = %04o, want 0600", info.Mode().Perm())
	}
	originalPath := filepath.Join(ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir}), recoveryViewA+".json")
	if !bytes.Equal(original, readFile(t, originalPath)) {
		t.Fatal("export modified the persisted original")
	}
}

// Archiving each name preserves the other generation, and removing the prior frees quota.
func TestIDERecoveryArchiveReleasesQuota(t *testing.T) {
	if !recoveryArchiveSupported {
		t.Skip("archive requires Linux/macOS")
	}
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	cfg := config.DaemonConfig{DataDir: dataDir}
	dir := ideRecoveryDirectory(cfg)
	canonical := filepath.Join(dir, recoveryViewA+".json")
	prior := filepath.Join(dir, "."+recoveryViewA+".prior")
	original := readFile(t, canonical)
	var backup ide.RecoveryBackup
	if err := json.Unmarshal(original, &backup); err != nil {
		t.Fatal(err)
	}
	backup.Documents[0].Text = recoveryPriorDraft
	writePrior(t, cfg, backup)
	next := backup
	next.ViewID = recoveryViewB
	priorData := readFile(t, prior)
	quota := int64(len(original) + len(priorData))
	if _, err := ide.WriteRecoveryBackup(cfg, next, quota); err == nil || err.Error() != "recovery data quota is exhausted" {
		t.Fatalf("expected quota exhaustion before archive, got %v", err)
	}
	for _, tc := range []struct {
		arg, path string
		data      []byte
	}{
		{recoveryViewA + ".prior", prior, priorData},
		{recoveryViewA, canonical, original},
	} {
		output := filepath.Join(t.TempDir(), "archive.json")
		code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "archive", "--draft", tc.arg, "--output", output, "--data-dir", dataDir)
		if code != 0 || stderr != "" || !strings.Contains(stdout, "(complete)") {
			t.Fatalf("archive %s: code=%d stdout=%q stderr=%q", tc.arg, code, stdout, stderr)
		}
		var compact bytes.Buffer
		if err := json.Compact(&compact, readFile(t, output)); err != nil || !bytes.Equal(compact.Bytes(), bytes.TrimSpace(tc.data)) {
			t.Fatalf("archive %s did not preserve the complete record: %v", tc.arg, err)
		}
		if info, err := os.Stat(output); err != nil || info.Mode().Perm() != 0o600 {
			t.Fatalf("output is not 0600: %v, %v", info, err)
		}
		if _, err := os.Lstat(tc.path); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("selected source still exists: %v", err)
		}
		if tc.path == prior {
			if !bytes.Equal(original, readFile(t, canonical)) {
				t.Fatal("archiving prior modified canonical")
			}
			if _, err := ide.WriteRecoveryBackup(cfg, next, quota); err != nil {
				t.Fatalf("quota was not released: %v", err)
			}
		}
	}
	if backup, err := ide.ReadRecoveryBackup(cfg, recoveryViewB, quota); err != nil || backup == nil {
		t.Fatalf("unrelated record was not preserved: %v", err)
	}
}

// The daemon's lock, an output conflict, and copy failures must leave the source intact.
func TestIDERecoveryArchiveFailuresKeepSource(t *testing.T) {
	if !recoveryArchiveSupported {
		t.Skip("archive requires Linux/macOS")
	}
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	dir := ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir})
	source := filepath.Join(dir, recoveryViewA+".json")
	original := readFile(t, source)
	targetDir := t.TempDir()
	output := filepath.Join(targetDir, "archive.json")
	attempt := func(path, want string) {
		t.Helper()
		code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "archive", "--draft", recoveryViewA, "--output", path, "--data-dir", dataDir)
		if code != 1 || stdout != "" || !strings.Contains(stderr, want) || strings.Contains(stderr, dataDir) {
			t.Fatalf("code=%d stdout=%q stderr=%q, want %q", code, stdout, stderr, want)
		}
		if !bytes.Equal(readFile(t, source), original) {
			t.Fatal("failed archive changed the source")
		}
	}
	t.Run("busy", func(t *testing.T) {
		lock, err := native.AcquireDirectoryLock(dataDir, native.DaemonLockFileName)
		if err != nil {
			t.Fatal(err)
		}
		defer lock.Close()
		attempt(output, "data directory is in use")
		if _, err := os.Lstat(output); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("busy archive created output: %v", err)
		}
	})
	writeFile(t, output, "keep me")
	attempt(output, "output file already exists")
	if string(readFile(t, output)) != "keep me" {
		t.Fatal("archive overwrote the existing output")
	}
	attempt(filepath.Join(targetDir, "missing", "archive.json"), "output file could not be created")
	link := filepath.Join(targetDir, "recovery-link")
	if err := os.Symlink(dir, link); err != nil {
		t.Fatal(err)
	}
	attempt(filepath.Join(link, "archive.json"), "output path must be outside")
}

// An incomplete record exports with explicit status rather than implied safety.
func TestIDERecoveryExportIncompleteStatus(t *testing.T) {
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, false))
	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewA, "--output", filepath.Join(t.TempDir(), "export.json"), "--data-dir", dataDir)
	if code != 0 || stderr != "" || !strings.Contains(stdout, "(incomplete)") {
		t.Fatalf("code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
}

// Rejected exports never create, truncate or modify the destination.
func TestIDERecoveryExportRefusesUnsafeDestination(t *testing.T) {
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	directory := ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir})
	existing := filepath.Join(t.TempDir(), "existing.json")
	writeFile(t, existing, "keep me\n")
	blocked := filepath.Join(t.TempDir(), "existing-directory")
	if err := os.Mkdir(blocked, 0o700); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(t.TempDir(), "recovery-link")
	if err := os.Symlink(directory, link); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	// Like /var and /private/var on macOS, this alias changes an ancestor's spelling.
	dataAlias := filepath.Join(t.TempDir(), "data-link")
	if err := os.Symlink(dataDir, dataAlias); err != nil {
		t.Fatal(err)
	}
	aliasedDirectory := ideRecoveryDirectory(config.DaemonConfig{DataDir: dataAlias})
	for _, tc := range []struct {
		name string
		args []string
		want string
	}{
		{name: "existing file", args: []string{"export", "--draft", recoveryViewA, "--output", existing}, want: "output file already exists"},
		{name: "existing directory", args: []string{"export", "--draft", recoveryViewA, "--output", blocked}, want: "output file already exists"},
		{name: "inside recovery", args: []string{"export", "--draft", recoveryViewA, "--output", filepath.Join(directory, recoveryViewB+".json")}, want: "output path must be outside the IDE recovery directory"},
		{name: "recovery directory", args: []string{"export", "--draft", recoveryViewA, "--output", directory}, want: "output path must be outside the IDE recovery directory"},
		{name: "aliased recovery directory", args: []string{"export", "--draft", recoveryViewA, "--output", aliasedDirectory}, want: "output path must be outside the IDE recovery directory"},
		{name: "symlinked recovery", args: []string{"export", "--draft", recoveryViewA, "--output", filepath.Join(link, recoveryViewB+".json")}, want: "output path must be outside the IDE recovery directory"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			args := append([]string{"daemon", "ide-recovery"}, tc.args...)
			code, stdout, stderr := runRecovery(t, append(args, "--data-dir", dataDir)...)
			if code != 1 || stdout != "" || stderr != "IDE recovery export failed: "+tc.want+"\n" {
				t.Fatalf("code=%d stdout=%q stderr=%q, want %q", code, stdout, stderr, tc.want)
			}
		})
	}
	if got := string(readFile(t, existing)); got != "keep me\n" {
		t.Fatalf("existing file was rewritten: %q", got)
	}
	entries, err := os.ReadDir(blocked)
	if err != nil || len(entries) != 0 {
		t.Fatalf("directory destination was modified: %v %v", entries, err)
	}
}

// Records that are not plain files are refused before the shared reader opens them.
func TestIDERecoveryRefusesNonRegularRecords(t *testing.T) {
	dataDir := seedRecovery(t)
	directory := ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir})
	if err := os.Mkdir(filepath.Join(directory, recoveryViewA+".json"), 0o700); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(t.TempDir(), "outside.json")
	writeFile(t, target, `{"viewId":"`+recoveryViewB+`"}`)
	if err := os.Symlink(target, filepath.Join(directory, recoveryViewB+".json")); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir)
	if code != 0 || stderr != "" || strings.Count(stdout, "recovery backup is not a regular file") != 2 {
		t.Fatalf("code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
	output := filepath.Join(t.TempDir(), "export.json")
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewB, "--output", output, "--data-dir", dataDir)
	if code != 1 || stdout != "" || stderr != "IDE recovery export failed: recovery backup is not a regular file\n" {
		t.Fatalf("symlink export code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
	if _, err := os.Stat(output); !os.IsNotExist(err) {
		t.Fatalf("rejected export left output behind: %v", err)
	}
}

// Argument and record validation fail closed with the fixed usage block or a safe message.
func TestIDERecoveryValidation(t *testing.T) {
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	dataFile := filepath.Join(t.TempDir(), "not-a-directory")
	writeFile(t, dataFile, "x")
	invalidTimeDir := seedRecovery(t)
	writeFile(t, filepath.Join(ideRecoveryDirectory(config.DaemonConfig{DataDir: invalidTimeDir}), recoveryViewB+".json"), `{"viewId":"`+recoveryViewB+`","bindingEpoch":"1","directory":"/workspace","createdAt":"not-a-time","complete":true,"documents":[]}`)
	corruptDir := seedRecovery(t)
	writeFile(t, filepath.Join(ideRecoveryDirectory(config.DaemonConfig{DataDir: corruptDir}), recoveryViewB+".json"), "{")

	for _, tc := range []struct {
		name string
		args []string
		want string
	}{
		{name: "unknown subcommand", args: []string{"restore", "--data-dir", dataDir}, want: ideRecoveryUsage + "\n"},
		{name: "missing subcommand", args: []string{"--data-dir", dataDir}, want: ideRecoveryUsage + "\n"},
		{name: "missing data dir", args: []string{"list"}, want: ideRecoveryUsage + "\n"},
		{name: "repeated data dir", args: []string{"list", "--data-dir", dataDir, "--data-dir", dataDir}, want: ideRecoveryUsage + "\n"},
		{name: "list positional", args: []string{"list", recoveryViewA, "--data-dir", dataDir}, want: ideRecoveryUsage + "\n"},
		{name: "export arity", args: []string{"export", recoveryViewA, "--data-dir", dataDir}, want: ideRecoveryUsage + "\n"},
		{name: "relative data dir", args: []string{"list", "--data-dir", "relative"}, want: ideRecoveryUsage + "\n"},
		{name: "missing data dir path", args: []string{"list", "--data-dir", filepath.Join(dataDir, "absent")}, want: "IDE recovery data directory is unavailable: directory does not exist\n"},
		{name: "data dir is a file", args: []string{"list", "--data-dir", dataFile}, want: "IDE recovery data directory is unavailable: directory is not a directory\n"},
		{name: "invalid view id", args: []string{"export", "--draft", "not-a-view", "--output", filepath.Join(t.TempDir(), "o.json"), "--data-dir", dataDir}, want: "IDE recovery export failed: viewId must be a canonical lowercase UUID\n"},
		{name: "relative output", args: []string{"export", "--draft", recoveryViewA, "--output", "out.json", "--data-dir", dataDir}, want: ideRecoveryUsage + "\n"},
		{name: "unknown view", args: []string{"export", "--draft", recoveryViewB, "--output", filepath.Join(t.TempDir(), "o.json"), "--data-dir", dataDir}, want: "IDE recovery export failed: recovery backup was not found\n"},
		{name: "missing output parent", args: []string{"export", "--draft", recoveryViewA, "--output", filepath.Join(t.TempDir(), "absent", "o.json"), "--data-dir", dataDir}, want: "IDE recovery export failed: output file could not be created: ENOENT\n"},
		{name: "corrupt record", args: []string{"export", "--draft", recoveryViewB, "--output", filepath.Join(t.TempDir(), "o.json"), "--data-dir", corruptDir}, want: "IDE recovery export failed: recovery backup is corrupt\n"},
		{name: "invalid timestamp", args: []string{"export", "--draft", recoveryViewB, "--output", filepath.Join(t.TempDir(), "o.json"), "--data-dir", invalidTimeDir}, want: "IDE recovery export failed: recovery backup timestamp is invalid\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			code, stdout, stderr := runRecovery(t, append([]string{"daemon", "ide-recovery"}, tc.args...)...)
			if code != 1 || stdout != "" || stderr != tc.want {
				t.Fatalf("code=%d stdout=%q stderr=%q, want stderr %q", code, stdout, stderr, tc.want)
			}
		})
	}

	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", invalidTimeDir)
	if code != 0 || stderr != "" || strings.Contains(stdout, "not-a-time") || !strings.Contains(stdout, `"problem": "recovery backup timestamp is invalid"`) {
		t.Fatalf("invalid timestamp listing code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
}

// POSIX permission failures stay path-free and never leave a partial copy.
func TestIDERecoveryPermissionAndCleanup(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root bypasses directory permissions")
	}
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	blocked := filepath.Join(t.TempDir(), "blocked")
	if err := os.Mkdir(blocked, 0o500); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.Chmod(blocked, 0o700) })
	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewA, "--output", filepath.Join(blocked, "out.json"), "--data-dir", dataDir)
	if code != 1 || stdout != "" || stderr != "IDE recovery export failed: output file could not be created: EACCES\n" {
		t.Fatalf("blocked destination code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
	unreadable := filepath.Join(ideRecoveryDirectory(config.DaemonConfig{DataDir: dataDir}), recoveryViewB+".json")
	writeFile(t, unreadable, `{"viewId":"`+recoveryViewB+`"}`)
	if err := os.Chmod(unreadable, 0o000); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.Chmod(unreadable, 0o600) })
	output := filepath.Join(t.TempDir(), "out.json")
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewB, "--output", output, "--data-dir", dataDir)
	if code != 1 || stdout != "" || stderr != "IDE recovery export failed: recovery backup is unreadable: EACCES\n" {
		t.Fatalf("unreadable record code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
	if _, err := os.Stat(output); !os.IsNotExist(err) {
		t.Fatalf("failed export left output behind: %v", err)
	}
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir)
	if code != 0 || stderr != "" || !strings.Contains(stdout, "recovery backup is unreadable: EACCES") {
		t.Fatalf("degraded listing code=%d stdout=%q stderr=%q", code, stdout, stderr)
	}
}

// The command needs no daemon configuration and is advertised by help.
func TestIDERecoveryIsLocalAndAdvertised(t *testing.T) {
	var helpOutput bytes.Buffer
	if err := run(context.Background(), []string{"--help"}, &helpOutput, nil); err != nil || !strings.Contains(helpOutput.String(), "recover IDE drafts") {
		t.Fatalf("help output=%q err=%v", helpOutput.String(), err)
	}
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	if _, err := os.Stat(filepath.Join(dataDir, "daemon.json")); !os.IsNotExist(err) {
		t.Fatalf("fixture unexpectedly has daemon configuration: %v", err)
	}
	if code, _, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir); code != 0 || stderr != "" {
		t.Fatalf("recovery required configuration: code=%d stderr=%q", code, stderr)
	}
}

// Recovery is no longer a top-level command.
func TestIDERecoveryRequiresDaemonGroup(t *testing.T) {
	if err := run(t.Context(), []string{"ide-recovery", "list"}, &bytes.Buffer{}, nil); err == nil {
		t.Fatal("legacy recovery route is still accepted")
	}
}

// A leftover prior record stays visible and exportable next to the canonical one, so an operator
// can compare both copies of one view before deciding which one to keep.
func TestIDERecoveryPriorRecord(t *testing.T) {
	dataDir := seedRecovery(t, seededBackup(recoveryViewA, true))
	cfg := config.DaemonConfig{DataDir: dataDir}
	// View A keeps a distinct, older and incomplete prior record; view B only has a prior record,
	// because its canonical copy never became durable.
	writePrior(t, cfg, ide.RecoveryBackup{
		ViewID: recoveryViewA, BindingEpoch: "6", Directory: filepath.Join(dataDir, "work"),
		CreatedAt: "2025-02-03T04:05:00Z", Complete: false,
		Documents: []ide.RecoveryDocument{{Path: "/workspace/draft.txt", Text: recoveryPriorDraft}},
	})
	writePrior(t, cfg, ide.RecoveryBackup{
		ViewID: recoveryViewB, BindingEpoch: "7", Directory: filepath.Join(dataDir, "work"),
		CreatedAt: "2025-02-03T04:05:06Z", Complete: true, Documents: []ide.RecoveryDocument{},
	})

	code, stdout, stderr := runRecovery(t, "daemon", "ide-recovery", "list", "--data-dir", dataDir)
	if code != 0 || stderr != "" {
		t.Fatalf("code=%d stderr=%q", code, stderr)
	}
	if strings.Contains(stdout, recoveryDraft) || strings.Contains(stdout, recoveryPriorDraft) {
		t.Fatalf("listing leaked draft content: %q", stdout)
	}
	var listing struct {
		Backups []ideRecoveryEntry `json:"backups"`
	}
	if err := json.Unmarshal([]byte(stdout), &listing); err != nil {
		t.Fatalf("listing is not JSON: %v in %q", err, stdout)
	}
	if len(listing.Backups) != 3 {
		t.Fatalf("listing = %#v", listing.Backups)
	}
	if got := listing.Backups[0]; got.ViewID != recoveryViewA || got.Prior || got.CreatedAt != "2025-02-03T04:05:06Z" || got.Complete == nil || !*got.Complete {
		t.Fatalf("canonical entry = %#v", got)
	}
	if got := listing.Backups[1]; got.ViewID != recoveryViewA || !got.Prior || got.CreatedAt != "2025-02-03T04:05:00Z" || got.Complete == nil || *got.Complete {
		t.Fatalf("prior entry = %#v", got)
	}
	if got := listing.Backups[2]; got.ViewID != recoveryViewB || !got.Prior {
		t.Fatalf("prior-only entry = %#v", got)
	}

	canonical := filepath.Join(t.TempDir(), "canonical.json")
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewA, "--output", canonical, "--data-dir", dataDir)
	if code != 0 || stderr != "" {
		t.Fatalf("canonical export code=%d stderr=%q", code, stderr)
	}
	if want := "Exported IDE recovery backup " + recoveryViewA + " (complete) to " + canonical + "\n"; stdout != want {
		t.Fatalf("canonical stdout = %q, want %q", stdout, want)
	}
	previous := filepath.Join(t.TempDir(), "prior.json")
	code, stdout, stderr = runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewA+".prior", "--output", previous, "--data-dir", dataDir)
	if code != 0 || stderr != "" {
		t.Fatalf("prior export code=%d stderr=%q", code, stderr)
	}
	if want := "Exported IDE recovery prior backup " + recoveryViewA + " (incomplete) to " + previous + "\n"; stdout != want {
		t.Fatalf("prior stdout = %q, want %q", stdout, want)
	}
	var canonicalBackup, priorBackup ide.RecoveryBackup
	if err := json.Unmarshal(readFile(t, canonical), &canonicalBackup); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(readFile(t, previous), &priorBackup); err != nil {
		t.Fatal(err)
	}
	if len(canonicalBackup.Documents) != 1 || canonicalBackup.Documents[0].Text != recoveryDraft || !canonicalBackup.Complete {
		t.Fatalf("canonical copy = %#v", canonicalBackup)
	}
	if len(priorBackup.Documents) != 1 || priorBackup.Documents[0].Text != recoveryPriorDraft || priorBackup.Complete || priorBackup.BindingEpoch != "6" {
		t.Fatalf("prior copy = %#v", priorBackup)
	}

	// A view whose canonical record is gone keeps its prior copy listable and exportable.
	if code, _, stderr = runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewB, "--output", filepath.Join(t.TempDir(), "b.json"), "--data-dir", dataDir); code != 1 || stderr != "IDE recovery export failed: recovery backup was not found\n" {
		t.Fatalf("missing canonical code=%d stderr=%q", code, stderr)
	}
	priorOnly := filepath.Join(t.TempDir(), "b-prior.json")
	if code, _, stderr = runRecovery(t, "daemon", "ide-recovery", "export", "--draft", recoveryViewB+".prior", "--output", priorOnly, "--data-dir", dataDir); code != 0 || stderr != "" {
		t.Fatalf("prior-only export code=%d stderr=%q", code, stderr)
	}
	if _, err := os.Stat(priorOnly); err != nil {
		t.Fatalf("prior-only copy missing: %v", err)
	}
}

// writeFile writes a synthetic fixture file, creating parents as needed.
func writeFile(t *testing.T, path, content string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}

func readFile(t *testing.T, path string) []byte {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return data
}
