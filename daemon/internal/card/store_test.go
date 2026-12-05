package card

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/native"
)

func TestOpenResolvesNameUUIDAndAmbiguity(t *testing.T) {
	store := newTestStore(t)
	createTestCard(t, store, testEnvironmentID, "Primary")
	createTestCard(t, store, testEnvironmentID2, "Shared name")
	createTestCard(t, store, testEnvironmentID3, "Shared name")

	named, err := store.Open("Primary")
	if err != nil {
		t.Fatalf("Open(exact name): %v", err)
	}
	if named.Metadata.EnvironmentID != testEnvironmentID {
		t.Errorf("name resolved environment ID = %q", named.Metadata.EnvironmentID)
	}
	if err := named.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := store.Open("Shared name"); !errors.Is(err, ErrAmbiguous) {
		t.Fatalf("Open(ambiguous name) error = %v, want ErrAmbiguous", err)
	}
	running, err := store.Open(strings.ToUpper(testEnvironmentID))
	if err != nil {
		t.Fatalf("Open(uppercase UUID): %v", err)
	}
	if running.Metadata.EnvironmentID != testEnvironmentID {
		t.Errorf("resolved environment ID = %q", running.Metadata.EnvironmentID)
	}
	if err := running.Close(); err != nil {
		t.Fatalf("Close(): %v", err)
	}
	running, err = store.Open("Shared name")
	if !errors.Is(err, ErrAmbiguous) {
		t.Fatalf("Open(ambiguous name after close) error = %v, want ErrAmbiguous", err)
	}
	if running != nil {
		t.Fatal("Open returned a running card for an ambiguous name")
	}
}

func TestOpenEnforcesSingleInstanceAndCanReopen(t *testing.T) {
	store := newTestStore(t)
	createTestCard(t, store, testEnvironmentID, "Worker")
	first, err := store.Open("Worker")
	if err != nil {
		t.Fatalf("first Open(): %v", err)
	}
	if second, err := store.Open(testEnvironmentID); !errors.Is(err, ErrRunning) || second != nil {
		t.Fatalf("second Open() = (%v, %v), want nil, ErrRunning", second, err)
	}
	if err := first.Close(); err != nil {
		t.Fatalf("Close(): %v", err)
	}
	reopened, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatalf("Open() after close: %v", err)
	}
	if err := reopened.Close(); err != nil {
		t.Fatalf("Close() after reopen: %v", err)
	}
}

func TestOpenRejectsCorruptCardFiles(t *testing.T) {
	for _, corrupt := range []string{"metadata", "token"} {
		t.Run(corrupt, func(t *testing.T) {
			store := newTestStore(t)
			dir := createTestCard(t, store, testEnvironmentID, "Worker")
			path, content := filepath.Join(dir, metadataFile), []byte("not-json")
			if corrupt == "token" {
				path, content = filepath.Join(dir, tokenFile), []byte("bad token\n")
			}
			if err := os.WriteFile(path, content, 0600); err != nil {
				t.Fatal(err)
			}
			if running, err := store.Open(testEnvironmentID); err == nil || running != nil {
				t.Fatalf("Open(corrupt %s) = (%v, %v), want rejection", corrupt, running, err)
			}
		})
	}
}

func TestPrivateHelpersCreateProtectedCardStorage(t *testing.T) {
	store := newTestStore(t)
	root, err := store.root(true)
	if err != nil {
		t.Fatalf("create card storage: %v", err)
	}
	if err := verifyPrivate(root, true); err != nil {
		t.Fatalf("verify card storage: %v", err)
	}
	dir := filepath.Join(root, testEnvironmentID)
	if err := makePrivateDirectory(dir); err != nil {
		t.Fatalf("make card directory: %v", err)
	}
	if err := verifyPrivate(dir, true); err != nil {
		t.Fatalf("verify card directory: %v", err)
	}
	file := filepath.Join(dir, tokenFile)
	if err := native.WritePrivateFile(file, []byte(testBindToken)); err != nil {
		t.Fatalf("write private token: %v", err)
	}
	if err := verifyPrivate(file, false); err != nil {
		t.Fatalf("verify private token: %v", err)
	}
}

func createTestCard(t *testing.T, store Store, id, name string) string {
	t.Helper()
	root, err := store.root(true)
	if err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(root, id)
	if err := makePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	metadata, err := json.Marshal(Metadata{
		StudioOrigin: "https://studio.example", EnvironmentID: id,
		EnvironmentName: name, StudioPublicKey: testPublicKey,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(filepath.Join(dir, metadataFile), append(metadata, '\n')); err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(filepath.Join(dir, tokenFile), []byte(testBindToken)); err != nil {
		t.Fatal(err)
	}
	return dir
}
