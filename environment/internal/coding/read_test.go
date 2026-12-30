package coding

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

func TestReadTextHeaderFormatsRangeAndNewlineMetadata(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sample.txt")
	if err := os.WriteFile(path, []byte("alpha\nbeta\ngamma\n"), 0600); err != nil {
		t.Fatal(err)
	}
	arguments, err := json.Marshal(map[string]any{"path": path})
	if err != nil {
		t.Fatal(err)
	}
	call := runtime.CapabilityCall{InvocationID: "read", Arguments: arguments}
	result, err := Provider{}.readCapability(context.Background(), call, runtime.CapabilityContext{})
	if err != nil || result.Error {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	want := "path: " + filepath.ToSlash(resolvedTestPath(t, path)) + "\nends_with_newline: yes\nrange: 1:1-3:5\n\n1|alpha\n2|beta\n3|gamma"
	if result.Contents[0].Text != want {
		t.Fatalf("text=%q want=%q", result.Contents[0].Text, want)
	}
}

func TestReadWindowArgumentsAreValidatedBeforeFilesystemAccess(t *testing.T) {
	path := filepath.Join(t.TempDir(), "missing.txt")
	arguments, err := json.Marshal(map[string]any{"path": path, "offset": 0})
	if err != nil {
		t.Fatal(err)
	}
	call := runtime.CapabilityCall{InvocationID: "invalid-window", Arguments: arguments}
	result, err := Provider{}.readCapability(context.Background(), call, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "offset must be a positive integer") || strings.Contains(result.Contents[0].Text, "no such file") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}

// Fs.read must not decode invalid bytes outside the requested first window.
func TestReadCapabilityUsesBoundedTextWindow(t *testing.T) {
	path := filepath.Join(t.TempDir(), "large.txt")
	data := append([]byte("first\n"), bytes.Repeat([]byte("later\n"), 100_000)...)
	data = append(data, 0xff)
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
	call := runtime.CapabilityCall{InvocationID: "bounded-read", Arguments: mustJSON(map[string]any{"path": path, "limit": 1})}
	result, err := Provider{}.readCapability(context.Background(), call, runtime.CapabilityContext{})
	if err != nil || result.Error {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	text := result.Contents[0].Text
	if !strings.Contains(text, "1|first") || !strings.Contains(text, "truncation_reason: line_limit") || strings.Contains(text, "ends_with_newline:") {
		t.Fatalf("unexpected first-window result %q", text)
	}
}

// The maximum offset is accepted, larger offsets are rejected, and omitted limit uses 2000.
func TestReadCapabilityOffsetBoundsAndDefaultLimit(t *testing.T) {
	path := filepath.Join(t.TempDir(), "lines.txt")
	if err := os.WriteFile(path, []byte(strings.Repeat("line\n", MaxReadLimit+1)), 0o600); err != nil {
		t.Fatal(err)
	}
	maxOffset := runtime.CapabilityCall{InvocationID: "max-offset", Arguments: mustJSON(map[string]any{"path": path, "offset": 2147483647})}
	result, err := Provider{}.readCapability(context.Background(), maxOffset, runtime.CapabilityContext{})
	if err != nil || result.Error || !strings.Contains(result.Contents[0].Text, "range: empty") {
		t.Fatalf("max offset result=%#v err=%v", result, err)
	}
	tooLarge := runtime.CapabilityCall{InvocationID: "too-large-offset", Arguments: mustJSON(map[string]any{"path": path, "offset": 2147483648})}
	result, err = Provider{}.readCapability(context.Background(), tooLarge, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "offset must be a positive integer") {
		t.Fatalf("too-large offset result=%#v err=%v", result, err)
	}
	defaultLimit := runtime.CapabilityCall{InvocationID: "default-limit", Arguments: mustJSON(map[string]any{"path": path})}
	result, err = Provider{}.readCapability(context.Background(), defaultLimit, runtime.CapabilityContext{})
	if err != nil || result.Error {
		t.Fatalf("default limit result=%#v err=%v", result, err)
	}
	text := result.Contents[0].Text
	if !strings.Contains(text, "range: 1:1-200:4") || !strings.Contains(text, "200|line") || strings.Contains(text, "201|line") || !strings.Contains(text, "truncation_reason: line_limit") {
		t.Fatalf("default limit output=%q", text)
	}
}

// Reading through a symlink resolves the reported path and LSP hook to the real file.
func TestReadCapabilityUsesResolvedExistingPath(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "target.txt")
	alias := filepath.Join(dir, "alias.txt")
	if err := os.WriteFile(target, []byte("content"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, alias); err != nil {
		t.Skipf("symlink unavailable: %v", err)
	}
	var lspPath string
	call := runtime.CapabilityCall{InvocationID: "resolved-read", Arguments: mustJSON(map[string]any{"path": alias})}
	provider := Provider{LSPStatus: func(path string) (string, bool) {
		lspPath = path
		return "go", true
	}}
	result, err := provider.readCapability(context.Background(), call, runtime.CapabilityContext{})
	if err != nil || result.Error {
		t.Fatalf("read result=%#v err=%v", result, err)
	}
	resolved, err := filepath.EvalSymlinks(target)
	if err != nil {
		t.Fatal(err)
	}
	if lspPath != resolved || !strings.Contains(result.Contents[0].Text, "path: "+filepath.ToSlash(resolved)+"\n") {
		t.Fatalf("LSP path=%q result=%q want resolved %q", lspPath, result.Contents[0].Text, resolved)
	}

	dirAlias := filepath.Join(t.TempDir(), "dir-alias")
	if err := os.Symlink(dir, dirAlias); err != nil {
		t.Fatal(err)
	}
	call.Arguments = mustJSON(map[string]any{"path": dirAlias})
	result, err = provider.readCapability(context.Background(), call, runtime.CapabilityContext{})
	want := "path: " + filepath.ToSlash(filepath.Dir(resolved)) + "\nkind: directory\n\nalias.txt\ntarget.txt"
	if err != nil || result.Error || result.Contents[0].Text != want {
		t.Fatalf("directory alias result=%#v err=%v", result, err)
	}
}

func TestVerifyReadHandleRejectsWrongTypeOrIdentityAndCloses(t *testing.T) {
	dir, otherDir := t.TempDir(), t.TempDir()
	file, otherFile := filepath.Join(dir, "file.txt"), filepath.Join(dir, "other.txt")
	for _, path := range []string{file, otherFile} {
		if err := os.WriteFile(path, []byte("same contents"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	for _, tc := range []struct{ name, checked, opened, message string }{
		{"expected file", file, dir, "path is not a regular file"},
		{"expected directory", dir, file, "path is not a directory"},
		{"different file", file, otherFile, "path changed before it could be read"},
		{"different directory", dir, otherDir, "path changed before it could be read"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			checked, err := statReadPath(tc.checked)
			if err != nil {
				t.Fatal(err)
			}
			f, err := os.OpenFile(tc.opened, os.O_RDONLY|readOpenFlags, 0)
			if err != nil {
				t.Fatal(err)
			}
			opened, err := verifyReadHandle(f, checked)
			closeErr := f.Close()
			result := errorResult("read", err)
			if opened != nil || !result.Error || !strings.Contains(string(result.Details), `"code":"INVALID_ARGUMENT"`) ||
				!strings.Contains(result.Contents[0].Text, tc.message+". The tool was not executed.") {
				t.Fatalf("expected rejected handle: info=%v result=%#v", opened, result)
			}
			if !errors.Is(closeErr, os.ErrClosed) {
				t.Fatalf("rejected handle was not closed: %v", closeErr)
			}
		})
	}
}

// Cancellation is honored before stat or opening the requested path.
func TestReadCapabilityChecksCancellationBeforeFilesystemAccess(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	call := runtime.CapabilityCall{InvocationID: "cancelled-read", Arguments: mustJSON(map[string]any{"path": filepath.Join(t.TempDir(), "missing.txt")})}
	result, err := Provider{}.readCapability(ctx, call, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "Operation cancelled.") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}
