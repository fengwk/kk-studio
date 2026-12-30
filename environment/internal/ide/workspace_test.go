package ide

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"syscall"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
)

// Verifies filesystem failures retain stable platform-neutral error codes.
func TestFilesystemErrorCodeMapping(t *testing.T) {
	notDirectoryCode := "ENOTDIR"
	if runtime.GOOS == "windows" {
		notDirectoryCode = "ENOENT"
	}
	for _, test := range []struct {
		err  error
		want string
	}{
		{fs.ErrNotExist, "ENOENT"},
		{fs.ErrPermission, "EACCES"},
		{fmt.Errorf("wrapped: %w", syscall.EACCES), "EACCES"},
		{syscall.ENOENT, "ENOENT"},
		{syscall.ENOTDIR, notDirectoryCode},
		{syscall.EPERM, "EACCES"},
		{errors.New("unknown filesystem failure"), "UNKNOWN"},
	} {
		if got := fsCode(test.err); got != test.want {
			t.Errorf("fsCode(%v)=%q want %q", test.err, got, test.want)
		}
	}
}

func TestIdentityAndEpochValidation(t *testing.T) {
	if got, err := ValidateViewID("123e4567-e89b-12d3-a456-426614174000"); err != nil || got == "" {
		t.Fatalf("valid UUID: got %q, err %v", got, err)
	}
	for _, value := range []string{"123E4567-E89B-12D3-A456-426614174000", "bad"} {
		if _, err := ValidateViewID(value); err == nil {
			t.Errorf("ValidateViewID(%q) succeeded", value)
		}
	}
	for _, value := range []string{"", "0", "01", "9223372036854775808", "-1"} {
		if _, err := ValidateBindingEpoch(value); err == nil {
			t.Errorf("ValidateBindingEpoch(%q) succeeded", value)
		}
	}
	if _, err := ValidateBindingEpoch("9223372036854775807"); err != nil {
		t.Fatalf("maximum epoch rejected: %v", err)
	}
}

func TestCanonicalDirectory(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "target")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	want, err := CanonicalDirectory(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Run("symlink", func(t *testing.T) {
		link := filepath.Join(root, "link")
		if err := os.Symlink(dir, link); err != nil {
			t.Skipf("symlinks unavailable: %v", err)
		}
		if got, err := CanonicalDirectory(link); err != nil || got != want {
			t.Fatalf("CanonicalDirectory(%q) = %q, want %q, err %v", link, got, want, err)
		}
	})
	if _, err := CanonicalDirectory("relative"); err == nil {
		t.Fatal("relative path accepted")
	}
	if _, err := CanonicalDirectory(filepath.Join(root, "missing")); err == nil {
		t.Fatal("missing path accepted")
	}
	if err := os.WriteFile(filepath.Join(root, "file"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := CanonicalDirectory(filepath.Join(root, "file")); err == nil {
		t.Fatal("regular file accepted")
	}
	if _, err := CanonicalDirectory("/invalid\x00path"); err == nil {
		t.Fatal("NUL path accepted")
	}
}

func TestWorkspaceFileContent(t *testing.T) {
	want := "{\n  \"folders\": [\n    {\n      \"path\": \"/work\"\n    }\n  ]\n}\n"
	if got := WorkspaceFileContent("/work"); got != want {
		t.Fatalf("workspace content mismatch:\n%s", got)
	}
}

// Verifies a view created without a directory registers an empty folder list.
func TestWorkspaceFileContentWithoutDirectory(t *testing.T) {
	want := "{\n  \"folders\": []\n}\n"
	if got := WorkspaceFileContent(""); got != want {
		t.Fatalf("zero-folder workspace content mismatch:\n%s", got)
	}
}

// Verifies the two Windows URI path shapes a VS Code client reports are converted natively.
func TestWindowsPathFromURIPath(t *testing.T) {
	for _, test := range []struct {
		input, want string
	}{
		{"/C:/work/project", `C:\work\project`},
		{"/c:/work/space", `c:\work\space`},
		{"/C:/", `C:\`},
		{"//server/share/project", `\\server\share\project`},
		// A percent sign is an actual file name character and is never decoded.
		{"/C:/work/100%25/50% off", `C:\work\100%25\50% off`},
		// Native and unrecognized shapes stay untouched.
		{`C:\work\project`, `C:\work\project`},
		{`\\server\share`, `\\server\share`},
		{"/opt/work", "/opt/work"},
		{"/1:/work", "/1:/work"},
		{"/C:work", "/C:work"},
		{"", ""},
	} {
		if got := windowsPathFromURIPath(test.input); got != test.want {
			t.Errorf("windowsPathFromURIPath(%q) = %q, want %q", test.input, got, test.want)
		}
	}
}

// Verifies only Windows clients need URI path conversion.
func TestNativeDirectoryPath(t *testing.T) {
	converted := windowsPathFromURIPath("/C:/work/project")
	if runtime.GOOS == "windows" {
		if got := nativeDirectoryPath("/C:/work/project"); got != converted {
			t.Fatalf("windows directory = %q, want %q", got, converted)
		}
		return
	}
	if got := nativeDirectoryPath("/C:/work/project"); got != "/C:/work/project" {
		t.Fatalf("non-windows directory = %q, want the reported path", got)
	}
}

// Verifies a view without a directory may only back up captured absolute dirty documents.
func TestRecoveryBackupDirectoryIsOptional(t *testing.T) {
	backup := RecoveryBackup{ViewID: "123e4567-e89b-42d3-a456-426614174000", BindingEpoch: "1", CreatedAt: "2025-01-01T00:00:00Z", Complete: true, Documents: []RecoveryDocument{{Path: filepath.Join(t.TempDir(), "draft.txt"), Text: "draft"}}}
	if err := validateBackup(backup); err != nil {
		t.Fatalf("zero-folder backup rejected: %v", err)
	}
	backup.Directory = "relative/directory"
	if err := validateBackup(backup); err == nil {
		t.Fatal("relative backup directory accepted")
	}
	backup.Directory = ""
	backup.Documents[0].Path = "relative/draft.txt"
	if err := validateBackup(backup); err == nil {
		t.Fatal("relative backup document accepted")
	}
}

func TestSafeErrorMessages(t *testing.T) {
	if got := FailureCode(ErrCancelled); got != "BUSY" {
		t.Fatalf("cancel code = %q", got)
	}
	if got := FailureCode(os.ErrPermission); got != "UNAVAILABLE" {
		t.Fatalf("unknown code = %q", got)
	}
	if got := FailureCode(NewError("visible", "DIRTY")); got != "DIRTY" {
		t.Fatalf("IdeError code = %q", got)
	}
	if got := NewError("default", "").Code; got != "UNAVAILABLE" {
		t.Fatalf("default code = %q", got)
	}
	if got := NewError("message", "BUSY").Error(); got != "message" {
		t.Fatalf("error text = %q", got)
	}
	if got := SafeMessage(NewError("visible", "BUSY")); got != "visible" {
		t.Fatalf("IdeError message = %q", got)
	}
	if got := SafeMessage(ErrCancelled); got != "ide request was cancelled" {
		t.Fatalf("cancel message = %q", got)
	}
	if got := SafeMessage(os.ErrPermission); got != "ide request failed" || strings.Contains(got, "permission") {
		t.Fatalf("unsafe error message = %q", got)
	}
}

func TestRecoverySafeErrors(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	if got, err := ReadRecoveryBackup(cfg, "123e4567-e89b-12d3-a456-426614174000", 1024); err != nil || got != nil {
		t.Fatalf("missing backup = %#v, %v", got, err)
	}
	path := filepath.Join(recoveryDirectory(cfg), "123e4567-e89b-12d3-a456-426614174000.json")
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte("{"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadRecoveryBackup(cfg, "123e4567-e89b-12d3-a456-426614174000", 1024); err == nil || err.Error() != "recovery backup is corrupt" {
		t.Fatalf("corrupt backup error = %v", err)
	}
	if err := os.WriteFile(path, []byte(strings.Repeat("x", 20)), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadRecoveryBackup(cfg, "123e4567-e89b-12d3-a456-426614174000", 1); err == nil || err.Error() != "recovery backup exceeds the configured quota" {
		t.Fatalf("oversize backup error = %v", err)
	}
	if _, err := ReadRecoveryBackup(cfg, "invalid", 1024); err == nil || err.Error() != "recovery backup is corrupt" {
		t.Fatalf("invalid view error = %v", err)
	}
}

func TestRecoveryFilesystemFailure(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	recovery := recoveryDirectory(cfg)
	if err := os.MkdirAll(filepath.Dir(recovery), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(recovery, []byte("not a directory"), 0o600); err != nil {
		t.Fatal(err)
	}
	backup := RecoveryBackup{ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1", Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "now", Documents: []RecoveryDocument{}}
	if _, err := WriteRecoveryBackup(cfg, backup, 4096); err == nil || err.Error() != "recovery directory is unavailable" {
		t.Fatalf("write failure = %v", err)
	}
	if _, err := ReadRecoveryBackup(cfg, backup.ViewID, 4096); err == nil || !strings.HasPrefix(err.Error(), "recovery backup is unreadable: ") || strings.Contains(err.Error(), cfg.DataDir) {
		t.Fatalf("read failure is not safe: %v", err)
	}
}

func TestDanglingRecoveryEntry(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("dangling symlink behavior differs on Windows")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	dir := recoveryDirectory(cfg)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(dir, "missing"), filepath.Join(dir, "dangling.json")); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	backup := RecoveryBackup{ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1", Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "now", Documents: []RecoveryDocument{}}
	if _, err := WriteRecoveryBackup(cfg, backup, 4096); err == nil || !strings.HasPrefix(err.Error(), "recovery quota could not be measured:") {
		t.Fatalf("dangling entry error = %v", err)
	}
}

func TestRecoveryAggregateQuota(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	first := RecoveryBackup{ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1", Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "now", Documents: []RecoveryDocument{}}
	second := first
	second.ViewID = "123e4567-e89b-12d3-a456-426614174001"
	bytes, err := WriteRecoveryBackup(cfg, first, 4096)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := WriteRecoveryBackup(cfg, second, bytes*2-1); err == nil || err.Error() != "recovery data quota is exhausted" {
		t.Fatalf("aggregate quota error = %v", err)
	}
	// A prior-only record retained after an interrupted publication still occupies quota.
	firstPath, err := recoveryPath(cfg, first.ViewID)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(firstPath, recoveryPriorPath(firstPath)); err != nil {
		t.Fatal(err)
	}
	if _, err := WriteRecoveryBackup(cfg, second, bytes*2-1); err == nil || err.Error() != "recovery data quota is exhausted" {
		t.Fatalf("aggregate quota ignored retained prior: %v", err)
	}
	if _, err := WriteRecoveryBackup(cfg, second, 0); err == nil || err.Error() != "recovery quota is invalid" {
		t.Fatalf("invalid quota error = %v", err)
	}
	if got, err := ReadRecoveryBackup(cfg, second.ViewID, 4096); err != nil || got != nil {
		t.Fatalf("rejected record = %#v, %v", got, err)
	}
}

// Verifies recovery record validation rejects invalid metadata and document fields.
func TestValidateRecoveryBackupFields(t *testing.T) {
	workspace, err := filepath.Abs(filepath.Join(t.TempDir(), "workspace"))
	if err != nil {
		t.Fatal(err)
	}
	documentPath := filepath.Join(workspace, "a")
	valid := RecoveryBackup{ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1", Directory: workspace, CreatedAt: "now", Documents: []RecoveryDocument{}}
	if err := validateBackup(valid); err != nil {
		t.Fatalf("valid backup rejected: %v", err)
	}
	invalid := []RecoveryBackup{
		{ViewID: "bad", BindingEpoch: "1", Directory: workspace, CreatedAt: "now", Documents: []RecoveryDocument{}},
		{ViewID: valid.ViewID, BindingEpoch: "0", Directory: workspace, CreatedAt: "now", Documents: []RecoveryDocument{}},
		{ViewID: valid.ViewID, BindingEpoch: "1", Directory: "relative", CreatedAt: "now", Documents: []RecoveryDocument{}},
		{ViewID: valid.ViewID, BindingEpoch: "1", Directory: workspace, Documents: []RecoveryDocument{}},
		{ViewID: valid.ViewID, BindingEpoch: "1", Directory: workspace, CreatedAt: "now"},
		{ViewID: valid.ViewID, BindingEpoch: "1", Directory: workspace, CreatedAt: "now", Documents: make([]RecoveryDocument, 257)},
		{ViewID: valid.ViewID, BindingEpoch: "1", Directory: workspace, CreatedAt: "now", Documents: []RecoveryDocument{{Path: "relative", Text: "x"}}},
		{ViewID: valid.ViewID, BindingEpoch: "1", Directory: workspace, CreatedAt: "now", Documents: []RecoveryDocument{{Path: documentPath, Text: string([]byte{0xff})}}},
	}
	for index, backup := range invalid {
		if err := validateBackup(backup); err == nil {
			t.Errorf("invalid backup %d accepted", index)
		}
	}
}

func TestCorruptRecoveryVariants(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174000"
	path := filepath.Join(recoveryDirectory(cfg), viewID+".json")
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	for _, content := range []string{`[]`, `{"viewId":"123e4567-e89b-12d3-a456-426614174000","bindingEpoch":"0","directory":"/work","createdAt":"now","complete":true,"documents":[]}`, `{"viewId":"123e4567-e89b-12d3-a456-426614174000","bindingEpoch":"1","directory":"/work","createdAt":"now","complete":true,"documents":[{"path":"/bad\u0000path","text":"x"}]}`} {
		if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := ReadRecoveryBackup(cfg, viewID, 4096); err == nil || err.Error() != "recovery backup is corrupt" {
			t.Errorf("content %s error = %v", content, err)
		}
	}
}

func TestRecoveryWriteAndReadLimits(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	backup := RecoveryBackup{ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1", Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "now", Documents: []RecoveryDocument{{Path: filepath.Join(cfg.DataDir, "work", "file"), Text: "unsaved"}}}
	if _, err := WriteRecoveryBackup(cfg, backup, 4096); err != nil {
		t.Fatal(err)
	}
	tooLarge := backup
	tooLarge.ViewID = "123e4567-e89b-12d3-a456-426614174001"
	if _, err := WriteRecoveryBackup(cfg, tooLarge, 1); err == nil {
		t.Fatal("over-quota write succeeded")
	} else {
		var quotaErr *RecoveryQuotaError
		if !errors.As(err, &quotaErr) {
			t.Fatalf("write error type = %T", err)
		}
	}
	if _, err := ReadRecoveryBackup(cfg, backup.ViewID, 0); err == nil {
		t.Fatal("zero read quota succeeded")
	} else {
		var quotaErr *RecoveryQuotaError
		if !errors.As(err, &quotaErr) {
			t.Fatalf("read error type = %T", err)
		}
	}
	got, err := ReadRecoveryBackup(cfg, backup.ViewID, 4096)
	if err != nil || got == nil || got.Documents[0].Text != "unsaved" {
		t.Fatalf("failed write damaged existing backup: %#v, %v", got, err)
	}
}

func TestPrivateRecoveryBudget(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	backup := RecoveryBackup{ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1", Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "now", Documents: []RecoveryDocument{{Path: filepath.Join(cfg.DataDir, "work", "file"), Text: "unsaved"}}}
	if _, err := WriteRecoveryBackup(cfg, backup, 4096); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(recoveryDirectory(cfg), backup.ViewID+".json")
	data, err := os.ReadFile(path)
	if err != nil || !strings.Contains(string(data), "unsaved") {
		t.Fatalf("stored backup data = %q, %v", data, err)
	}
	if _, err := WriteRecoveryBackup(cfg, backup, 1); err == nil {
		t.Fatal("over-quota replacement succeeded")
	}
	got, err := ReadRecoveryBackup(cfg, backup.ViewID, 4096)
	if err != nil || got == nil || got.Documents[0].Text != "unsaved" {
		t.Fatalf("failed replacement damaged backup: %#v, %v", got, err)
	}
}

func TestRecoveryRoundTrip(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	backup := RecoveryBackup{
		ViewID: "123e4567-e89b-12d3-a456-426614174000", BindingEpoch: "1",
		Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "2025-01-01T00:00:00Z", Complete: true,
		Documents: []RecoveryDocument{{Path: filepath.Join(cfg.DataDir, "work", "a.go"), Text: "unsaved"}},
	}
	if _, err := WriteRecoveryBackup(cfg, backup, 1024); err != nil {
		t.Fatal(err)
	}
	got, err := ReadRecoveryBackup(cfg, backup.ViewID, 1024)
	if err != nil || got == nil || got.Documents[0].Text != "unsaved" {
		t.Fatalf("read backup = %#v, %v", got, err)
	}
}

// durableBackup returns one valid backup for the given config and view.
func durableBackup(cfg config.DaemonConfig, viewID, text string) RecoveryBackup {
	return RecoveryBackup{
		ViewID: viewID, BindingEpoch: "1", Directory: filepath.Join(cfg.DataDir, "work"), CreatedAt: "2025-01-01T00:00:00Z",
		Complete: true, Documents: []RecoveryDocument{{Path: filepath.Join(cfg.DataDir, "work", "draft.txt"), Text: text}},
	}
}

// Verifies a durable publication flushes the record and every dependent directory entry.
func TestDurableRecoveryPublishesSyncedRecord(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	backup := durableBackup(cfg, "123e4567-e89b-12d3-a456-426614174000", "unsaved")
	var synced []string
	written, err := writeRecoveryBackup(cfg, backup, 4096, func(path string) error {
		synced = append(synced, path)
		return nil
	})
	if err != nil || written <= 0 {
		t.Fatalf("durable write = %d, %v", written, err)
	}
	got, err := ReadRecoveryBackup(cfg, backup.ViewID, 4096)
	if err != nil || got == nil || got.Documents[0].Text != "unsaved" {
		t.Fatalf("read backup = %#v, %v", got, err)
	}
	dir := recoveryDirectory(cfg)
	if want := []string{cfg.DataDir, filepath.Dir(dir), dir}; !slices.Equal(synced, want) {
		t.Fatalf("synced directories = %v, want %v", synced, want)
	}
	if _, err := os.Lstat(recoveryPriorPath(filepath.Join(recoveryDirectory(cfg), backup.ViewID+".json"))); !os.IsNotExist(err) {
		t.Fatalf("successful publication left a prior link: %v", err)
	}
}

// Verifies a failed flush restores the previous record and reports no durable publication.
func TestDurableRecoverySyncFailureRestoresPrevious(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174000"
	previous := durableBackup(cfg, viewID, "previous")
	if _, err := writeDurableRecoveryBackup(cfg, previous, 4096); err != nil {
		t.Fatal(err)
	}
	var synced []string
	failing := func(path string) error {
		synced = append(synced, path)
		if path == cfg.DataDir {
			current, err := ReadRecoveryBackup(cfg, viewID, 4096)
			if err != nil || current == nil || current.Documents[0].Text != "replacement" {
				t.Fatal("ancestor flush did not follow publication of the replacement")
			}
			prior, err := readRecoveryBackup(cfg, viewID, 4096, true)
			if err != nil || prior == nil || prior.Documents[0].Text != "previous" {
				t.Fatal("ancestor flush did not retain the rollback copy")
			}
			return errors.New("injected flush failure after rename")
		}
		return nil
	}
	if _, err := writeRecoveryBackup(cfg, durableBackup(cfg, viewID, "replacement"), 4096, failing); err == nil || err.Error() != "recovery backup could not be made durable" {
		t.Fatalf("flush failure error = %v", err)
	}
	dir := recoveryDirectory(cfg)
	// Flush the prior link before rename, then flush the restored record after rollback.
	if want := []string{dir, cfg.DataDir, dir}; !slices.Equal(synced, want) {
		t.Fatalf("synced directories = %v, want %v", synced, want)
	}
	got, err := ReadRecoveryBackup(cfg, viewID, 4096)
	if err != nil || got == nil || got.Documents[0].Text != "previous" {
		t.Fatalf("previous record after rollback = %#v, %v", got, err)
	}
}

// Verifies a first publication whose flush fails leaves no record behind.
func TestDurableRecoverySyncFailureWithoutPrevious(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174001"
	failing := func(string) error { return errors.New("injected flush failure") }
	if _, err := writeRecoveryBackup(cfg, durableBackup(cfg, viewID, "unsaved"), 4096, failing); err == nil {
		t.Fatal("failed flush published a record")
	}
	if got, err := ReadRecoveryBackup(cfg, viewID, 4096); err != nil || got != nil {
		t.Fatalf("failed first publication left a record: %#v, %v", got, err)
	}
	entries, err := os.ReadDir(recoveryDirectory(cfg))
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 0 {
		t.Fatalf("failed publication left files: %v", entries)
	}
}

// Verifies a leftover prior link from a failed rollback is restored instead of being replaced.
func TestDurableRecoveryRestoresLeftoverPrior(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174002"
	failed := durableBackup(cfg, viewID, "only-copy")
	quota, err := writeDurableRecoveryBackup(cfg, failed, 4096)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(recoveryDirectory(cfg), viewID+".json")
	if err := os.Rename(path, recoveryPriorPath(path)); err != nil {
		t.Fatal(err)
	}
	// The new payload is exactly as large as the only copy left on disk.
	replacement := durableBackup(cfg, viewID, "new-draft")
	if _, err := WriteRecoveryBackup(cfg, replacement, 4096); err == nil {
		t.Fatal("best-effort write bypassed prior reconciliation")
	}
	other := durableBackup(cfg, "123e4567-e89b-12d3-a456-426614174003", "new-draft")
	if _, err := writeDurableRecoveryBackup(cfg, other, quota); err == nil || err.Error() != "recovery data quota is exhausted" {
		t.Fatalf("other view ignored prior: %v", err)
	}
	if n, err := writeDurableRecoveryBackup(cfg, replacement, quota); err != nil || n != quota {
		t.Fatalf("replacement wrote %d, want %d: %v", n, quota, err)
	}
	if _, err := os.Lstat(recoveryPriorPath(path)); !os.IsNotExist(err) {
		t.Fatalf("publication left a prior link: %v", err)
	}
	got, err := ReadRecoveryBackup(cfg, viewID, quota)
	if err != nil || got == nil || got.Documents[0].Text != "new-draft" {
		t.Fatalf("read backup = %#v, %v", got, err)
	}
}

func TestDurableRecoveryCountsAmbiguousPrior(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174002"
	backup := durableBackup(cfg, viewID, "current")
	n, err := writeDurableRecoveryBackup(cfg, backup, 4096)
	if err != nil {
		t.Fatal(err)
	}
	path, err := recoveryPath(cfg, viewID)
	if err != nil {
		t.Fatal(err)
	}
	prior, err := json.Marshal(durableBackup(cfg, viewID, "earlier"))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(recoveryPriorPath(path), prior, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := writeDurableRecoveryBackup(cfg, backup, n); err == nil || err.Error() != "recovery data quota is exhausted" {
		t.Fatalf("ambiguous prior not counted: %v", err)
	}
	if _, err := writeDurableRecoveryBackup(cfg, backup, 4096); err == nil || err.Error() != "recovery backup is unavailable" {
		t.Fatalf("ambiguous prior not rejected: %v", err)
	}
	if got, err := readRecoveryBackup(cfg, viewID, 4096, true); err != nil || got == nil || got.Documents[0].Text != "earlier" {
		t.Fatalf("prior after refused publication = %#v, %v", got, err)
	}
}

// Verifies an unusable leftover prior entry fails closed instead of overwriting it.
func TestDurableRecoveryRejectsUnusablePrior(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174003"
	backup := durableBackup(cfg, viewID, "unsaved")
	if _, err := writeDurableRecoveryBackup(cfg, backup, 4096); err != nil {
		t.Fatal(err)
	}
	prior := recoveryPriorPath(filepath.Join(recoveryDirectory(cfg), viewID+".json"))
	if err := os.Mkdir(prior, 0o700); err != nil {
		t.Fatal(err)
	}
	if _, err := writeDurableRecoveryBackup(cfg, durableBackup(cfg, viewID, "replacement"), 4096); err == nil || err.Error() != "recovery backup is unavailable" {
		t.Fatalf("unusable prior error = %v", err)
	}
	if got, err := ReadRecoveryBackup(cfg, viewID, 4096); err != nil || got == nil || got.Documents[0].Text != "unsaved" {
		t.Fatalf("record after refused publication = %#v, %v", got, err)
	}
}

// Verifies the durable path cannot silently degrade to a weaker guarantee when a platform cannot
// flush directory entries, and that it publishes nothing in that case.
func TestDurableRecoveryFailsClosedWithoutDirectorySync(t *testing.T) {
	if recoveryDirectorySyncSupported {
		t.Skip("this platform supports durable recovery publication")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	backup := durableBackup(cfg, "123e4567-e89b-12d3-a456-426614174004", "unsaved")
	if _, err := writeDurableRecoveryBackup(cfg, backup, 4096); err == nil || err.Error() != "recovery backup durability is not supported on this platform" {
		t.Fatalf("unsupported platform error = %v", err)
	}
	if _, err := os.Lstat(recoveryDirectory(cfg)); !os.IsNotExist(err) {
		t.Fatalf("refused durable write created the recovery directory: %v", err)
	}
}

// Verifies a prior link left by an earlier success is dropped rather than resurrected over the
// record it already protects.
func TestDurableRecoveryDropsStalePrior(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174005"
	if _, err := writeDurableRecoveryBackup(cfg, durableBackup(cfg, viewID, "first"), 4096); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(recoveryDirectory(cfg), viewID+".json")
	// A publication that published successfully but failed to unlink its prior link leaves this state.
	if err := os.Link(path, recoveryPriorPath(path)); err != nil {
		t.Fatal(err)
	}
	if _, err := writeDurableRecoveryBackup(cfg, durableBackup(cfg, viewID, "second"), 4096); err != nil {
		t.Fatal(err)
	}
	got, err := ReadRecoveryBackup(cfg, viewID, 4096)
	if err != nil || got == nil || got.Documents[0].Text != "second" {
		t.Fatalf("read backup = %#v, %v", got, err)
	}
	if _, err := os.Lstat(recoveryPriorPath(path)); !os.IsNotExist(err) {
		t.Fatalf("stale prior link survived: %v", err)
	}
}

// Verifies an unobtainable previous-record link fails closed without publishing or leaving
// temporary files behind.
func TestDurableRecoveryRejectsUnlinkablePrior(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unsupported on this platform")
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	viewID := "123e4567-e89b-12d3-a456-426614174006"
	if err := os.MkdirAll(recoveryDirectory(cfg), 0o700); err != nil {
		t.Fatal(err)
	}
	// A directory at the record path cannot be hard linked, so the previous record cannot be kept.
	if err := os.Mkdir(filepath.Join(recoveryDirectory(cfg), viewID+".json"), 0o700); err != nil {
		t.Fatal(err)
	}
	if _, err := writeDurableRecoveryBackup(cfg, durableBackup(cfg, viewID, "unsaved"), 4096); err == nil {
		t.Fatal("publication succeeded without a previous-record link")
	}
	entries, err := os.ReadDir(recoveryDirectory(cfg))
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), ".recovery-") {
			t.Fatalf("refused publication left a temporary file: %s", entry.Name())
		}
	}
}
