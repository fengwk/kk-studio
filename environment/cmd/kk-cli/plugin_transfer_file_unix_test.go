//go:build unix

package main

import (
	"path/filepath"
	"testing"

	"golang.org/x/sys/unix"
)

func TestToolFileRejectsFIFOWithoutWriter(t *testing.T) {
	path := filepath.Join(t.TempDir(), "input")
	if err := unix.Mkfifo(path, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := readToolArgumentFile(path); err == nil {
		t.Fatal("MCP text input accepted a FIFO")
	}
	if _, err := readPluginText(path); err == nil {
		t.Fatal("plugin text input accepted a FIFO")
	}
	if _, err := openPluginFiles(map[string]string{"input": path}); err == nil {
		t.Fatal("plugin upload accepted a FIFO")
	}
}
