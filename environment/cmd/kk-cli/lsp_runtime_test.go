package main

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

func TestBundledLSPNodeIgnoresWorkspaceAndNodeOverrides(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("requires a POSIX executable fixture")
	}
	const fixture = `#!/bin/sh
[ "$1" = --version ] && [ -z "$NODE_OPTIONS$NODE_PATH" ] || exit 1
printf '%s\n' v24.0.0
`
	workspace := t.TempDir()
	foreign := filepath.Join(workspace, "node")
	if err := os.WriteFile(foreign, []byte(fixture), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", workspace)
	t.Setenv("NODE_OPTIONS", "--require=./project-preload.js")
	t.Setenv("NODE_PATH", workspace)
	distribution := t.TempDir()
	if got := bundledLSPNode(t.Context(), distribution); got != "" {
		t.Fatal("used an executable from PATH")
	}
	path := filepath.Join(distribution, "runtime", "code-server", "lib", "node")
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(foreign, path); err != nil {
		t.Fatal(err)
	}
	if got := bundledLSPNode(t.Context(), distribution); got != "" {
		t.Fatal("used an executable outside the distribution")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(fixture), 0700); err != nil {
		t.Fatal(err)
	}
	want, err := filepath.EvalSymlinks(path)
	if err != nil {
		t.Fatal(err)
	}
	if got := bundledLSPNode(t.Context(), distribution); got != want {
		t.Fatalf("bundled Runtime = %q, want %q", got, want)
	}
}
