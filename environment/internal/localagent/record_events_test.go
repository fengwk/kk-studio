package localagent

import (
	"os"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

func eventFixture(t *testing.T) (string, *journalRecord) {
	t.Helper()
	dir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	return dir, &journalRecord{Format: 1, Last: 2, Events: [][]byte{[]byte("first"), []byte("second")}, bodyBytes: 11}
}

func TestEventRecoveryCrashBoundaries(t *testing.T) {
	for _, last := range []uint64{0, 1, 2} {
		t.Run(string(rune('0'+last)), func(t *testing.T) {
			dir, r := eventFixture(t)
			if err := r.appendEvents(dir, "run"); err != nil {
				t.Fatal(err)
			}
			// Persisted metadata can precede either event append; extra tail is not delivery evidence.
			recovered := &journalRecord{Format: 1, Last: last}
			if err := recovered.loadEvents(dir, "run"); err != nil {
				t.Fatal(err)
			}
			if recovered.Last != last || recovered.Floor > last {
				t.Fatalf("invented cursor: %+v", recovered)
			}
			if last == 2 && len(recovered.Events) != 2 {
				t.Fatal("durable frames lost")
			}
		})
	}
}

func TestEventCorruptionReportsGap(t *testing.T) {
	for _, where := range []string{"tail", "middle"} {
		t.Run(where, func(t *testing.T) {
			dir, r := eventFixture(t)
			if err := r.appendEvents(dir, "run"); err != nil {
				t.Fatal(err)
			}
			path := eventPath(dir, "run", 1)
			file, err := os.OpenFile(path, os.O_RDWR, 0)
			if err != nil {
				t.Fatal(err)
			}
			if where == "tail" {
				err = file.Truncate(39)
			} else {
				_, err = file.WriteAt([]byte{255}, 16)
			}
			if err != nil {
				t.Fatal(err)
			}
			if err = file.Close(); err != nil {
				t.Fatal(err)
			}
			recovered := &journalRecord{Format: 1, Last: 2}
			if err = recovered.loadEvents(dir, "run"); err != nil {
				t.Fatal(err)
			}
			if recovered.Floor != 2 || len(recovered.Events) != 0 {
				t.Fatal("corrupt stream presented as complete")
			}
		})
	}
}

func TestEventsRejectSymlink(t *testing.T) {
	dir, r := eventFixture(t)
	target := dir + "/target"
	if err := os.WriteFile(target, nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, eventPath(dir, "run", 1)); err != nil {
		t.Skipf("symlink unavailable: %v", err)
	}
	if r.appendEvents(dir, "run") == nil {
		t.Fatal("accepted symlink")
	}
}

func TestEveryPartialAppendBoundary(t *testing.T) {
	for cut := int64(0); cut < 43; cut++ {
		dir, r := eventFixture(t)
		if err := r.appendEvents(dir, "run"); err != nil {
			t.Fatal(err)
		}
		path := eventPath(dir, "run", 1)
		if err := os.Truncate(path, cut); err != nil {
			t.Fatal(err)
		}
		recovered := &journalRecord{Format: 1, Last: 2}
		if err := recovered.loadEvents(dir, "run"); err != nil {
			t.Fatalf("cut %d: %v", cut, err)
		}
		if recovered.Floor != 2 {
			t.Fatalf("partial append at %d was complete", cut)
		}
	}
}
