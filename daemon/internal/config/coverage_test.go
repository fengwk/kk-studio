package config

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

func TestConfigValidationHelpers(t *testing.T) {
	if validStringList(nil, true) || !validStringList(nil, false) || !validStringList([]string{"a", "b"}, true) || validStringList([]string{" "}, false) || validStringList([]string{"bad\x00value"}, false) {
		t.Fatal("string-list validation returned an unexpected result")
	}
	for _, path := range []string{"a/b", "README.md"} {
		if !validRelativePath(path) {
			t.Fatalf("valid relative path %q rejected", path)
		}
	}
	for _, path := range []string{"", ".", "..", "a/../b", "a//b", `/absolute`, `a\\b`, "a:b", "a\x00b"} {
		if validRelativePath(path) {
			t.Fatalf("invalid relative path %q accepted", path)
		}
	}
	if hasControl("safe") || !hasControl("line\u2028break") {
		t.Fatal("control-character validation returned an unexpected result")
	}
}

func TestResolveExecutableBranches(t *testing.T) {
	resolved, err := ResolveExecutable(os.Args[0])
	if err != nil || !filepath.IsAbs(resolved) {
		t.Fatalf("test executable resolution = %q, %v", resolved, err)
	}
	for _, value := range []string{"", filepath.Join(t.TempDir(), "missing")} {
		if _, err := ResolveExecutable(value); err == nil {
			t.Fatalf("resolved invalid executable %q", value)
		}
	}
	if _, err := ResolveExecutable(t.TempDir()); err == nil {
		t.Fatal("accepted a directory as an executable")
	}
	if runtime.GOOS != "windows" {
		path := filepath.Join(t.TempDir(), "not-executable")
		if err := os.WriteFile(path, []byte("data"), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := ResolveExecutable(path); err == nil {
			t.Fatal("accepted a non-executable file")
		}
	}
	testExecutable := os.Args[0]
	if resolved, err := ResolveBash(&testExecutable); err != nil || resolved == "" {
		t.Fatalf("ResolveBash(test executable) = %q, %v", resolved, err)
	}
	invalidBash := filepath.Join(t.TempDir(), "missing-bash")
	if _, err := ResolveBash(&invalidBash); err == nil {
		t.Fatal("resolved a missing configured Bash executable")
	}
}
