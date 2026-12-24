package native

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

const (
	leftoverEnvironment      = "123e4567-e89b-42d3-a456-426614174000"
	otherLeftoverEnvironment = "123e4567-e89b-42d3-a456-426614174001"
)

func leftoverFixture(t *testing.T, path string) string {
	t.Helper()
	if err := os.MkdirAll(filepath.Join(path, "nested"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(path, "nested", "file"), []byte("fixture"), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func requirePresent(t *testing.T, path string, want bool) {
	t.Helper()
	if _, err := os.Lstat(path); (err == nil) != want || err != nil && !errors.Is(err, os.ErrNotExist) {
		t.Errorf("%s present=%v (%v), want %v", path, err == nil, err, want)
	}
}

func isolateTemp(t *testing.T) string {
	t.Helper()
	temp := t.TempDir()
	for _, name := range []string{"TMPDIR", "TMP", "TEMP"} {
		t.Setenv(name, temp)
	}
	return temp
}

// Only idle directories this Environment data directory created are removed.
func TestRemoveLeftoverDirectoriesKeepsForeignAndBusyEntries(t *testing.T) {
	parent, dataDir := t.TempDir(), t.TempDir()
	prefix := EnvironmentTempPrefix("kind-", leftoverEnvironment, dataDir)
	stale := leftoverFixture(t, filepath.Join(parent, prefix+"1"))
	busy := leftoverFixture(t, filepath.Join(parent, prefix+"2"))
	unknown := leftoverFixture(t, filepath.Join(parent, prefix+"3"))
	kept := []string{
		busy, unknown,
		leftoverFixture(t, filepath.Join(parent, EnvironmentTempPrefix("kind-", otherLeftoverEnvironment, dataDir)+"1")),
		leftoverFixture(t, filepath.Join(parent, EnvironmentTempPrefix("kind-", leftoverEnvironment, t.TempDir())+"1")),
		leftoverFixture(t, filepath.Join(parent, "kind-1")),
		leftoverFixture(t, filepath.Join(parent, prefix)),
		leftoverFixture(t, filepath.Join(parent, prefix+"1-copy")),
	}
	file := filepath.Join(parent, prefix+"4")
	if err := os.WriteFile(file, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	kept = append(kept, file)

	root, err := os.OpenRoot(parent)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	probeFailure := errors.New("probe failed")
	count, err := RemoveLeftoverDirectories(root, prefix, func(path string) (bool, error) {
		if path == unknown {
			return false, probeFailure
		}
		return path == busy, nil
	})
	if count != 1 || !errors.Is(err, probeFailure) {
		t.Fatalf("busy=%d err=%v", count, err)
	}
	requirePresent(t, stale, false)
	for _, path := range kept {
		requirePresent(t, path, true)
	}
}

// Links are neither treated as leftovers nor followed while a leftover is removed.
func TestRemoveLeftoverDirectoriesDoesNotFollowLinks(t *testing.T) {
	parent := t.TempDir()
	outside := leftoverFixture(t, filepath.Join(t.TempDir(), "outside"))
	prefix := EnvironmentTempPrefix("kind-", leftoverEnvironment, parent)
	stale := leftoverFixture(t, filepath.Join(parent, prefix+"1"))
	link := filepath.Join(parent, prefix+"2")
	for _, path := range []string{link, filepath.Join(stale, "linked")} {
		if err := os.Symlink(outside, path); err != nil {
			t.Skipf("symlinks unavailable: %v", err)
		}
	}
	root, err := os.OpenRoot(parent)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	if busy, err := RemoveLeftoverDirectories(root, prefix, nil); busy != 0 || err != nil {
		t.Fatalf("busy=%d err=%v", busy, err)
	}
	requirePresent(t, stale, false)
	requirePresent(t, link, true)
	requirePresent(t, filepath.Join(outside, "nested", "file"), true)
}

// A scope without a published process is stale; another Environment's state is not inspected.
func TestCleanupProcessStateRemovesUnpublishedScopeOfOwnEnvironment(t *testing.T) {
	isolateTemp(t)
	dataDir := t.TempDir()
	var directories []string
	for _, environmentID := range []string{leftoverEnvironment, otherLeftoverEnvironment} {
		directory, err := createStateDir(EnvironmentTempPrefix(stateDirPrefix, environmentID, dataDir))
		if err != nil {
			t.Fatal(err)
		}
		directories = append(directories, directory)
	}
	if err := CleanupProcessState(context.Background(), leftoverEnvironment, dataDir); err != nil {
		t.Fatal(err)
	}
	requirePresent(t, directories[0], false)
	requirePresent(t, directories[1], true)
}
