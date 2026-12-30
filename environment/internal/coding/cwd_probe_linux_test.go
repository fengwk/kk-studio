package coding

import (
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestReadDirectoryForCwdProbeDoesNotTraverseDescendants(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"first", "second"} {
		if err := os.MkdirAll(filepath.Join(root, name, "nested"), 0700); err != nil {
			t.Fatal(err)
		}
	}
	fd, err := syscall.InotifyInit1(syscall.IN_NONBLOCK | syscall.IN_CLOEXEC)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Close(fd)
	if _, err := syscall.InotifyAddWatch(fd, root, syscall.IN_OPEN); err != nil {
		t.Fatal(err)
	}
	result := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": root, "limit": 1}, nil)
	if result.Error {
		t.Fatalf("fs.read: %+v", result)
	}
	// Opening the watched root produces a nameless event. Opening any child
	// also queues its name on the parent, even if no child results are returned.
	var events [4096]byte
	if n, err := syscall.Read(fd, events[:]); err != nil || n != syscall.SizeofInotifyEvent {
		t.Fatalf("expected only the root open event, got %d bytes, err=%v", n, err)
	}
}
