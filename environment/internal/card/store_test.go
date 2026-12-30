package card

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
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
	if named.Metadata.EnvironmentID != 9007199254740993 {
		t.Errorf("name resolved environment ID = %d", named.Metadata.EnvironmentID)
	}
	if err := named.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := store.Open("Shared name"); !errors.Is(err, ErrAmbiguous) {
		t.Fatalf("Open(ambiguous name) error = %v, want ErrAmbiguous", err)
	}
	running, err := store.Open(testDeploymentID + "." + testEnvironmentID)
	if err != nil {
		t.Fatalf("Open(uppercase UUID): %v", err)
	}
	if running.Metadata.EnvironmentID != 9007199254740993 {
		t.Errorf("resolved environment ID = %d", running.Metadata.EnvironmentID)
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

func TestReplacePublishesMetadataAndTokenWhileHoldingCardLock(t *testing.T) {
	store := newTestStore(t)
	createTestCard(t, store, testEnvironmentID, "Before")
	existing, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatalf("Open(): %v", err)
	}
	replacement := Metadata{
		StudioOrigin: "https://studio.example", DeploymentID: testDeploymentID, EnvironmentID: 9007199254740993,
		EnvironmentName: "After", StudioPublicKey: testPublicKey,
	}
	if err := store.Replace(existing, replacement, "replacement-token"); err != nil {
		t.Fatalf("Replace(): %v", err)
	}
	if _, err := store.Open(testEnvironmentID); !errors.Is(err, ErrRunning) {
		t.Fatalf("Open() while replacement lock is held = %v, want ErrRunning", err)
	}
	if err := existing.Close(); err != nil {
		t.Fatalf("Close(): %v", err)
	}
	updated, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatalf("Open() after replacement: %v", err)
	}
	defer updated.Close()
	if updated.Metadata != replacement || updated.Token() != "replacement-token" {
		t.Fatalf("replacement card = (%#v, token present %v)", updated.Metadata, updated.Token() == "replacement-token")
	}
}

func TestReplaceRejectsInvalidOrStaleReplacementWithoutChangingCard(t *testing.T) {
	store := newTestStore(t)
	createTestCard(t, store, testEnvironmentID, "Before")
	existing, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatalf("Open(): %v", err)
	}
	defer existing.Close()
	invalid := Metadata{
		StudioOrigin: "https://studio.example", DeploymentID: testDeploymentID, EnvironmentID: 9007199254740993,
		EnvironmentName: "After", StudioPublicKey: "invalid-key",
	}
	if err := store.Replace(existing, invalid, "replacement-token"); err == nil {
		t.Fatal("Replace() accepted invalid metadata")
	}
	valid := Metadata{
		StudioOrigin: "https://studio.example", DeploymentID: testDeploymentID, EnvironmentID: 9007199254740993,
		EnvironmentName: "After", StudioPublicKey: testPublicKey,
	}
	if err := store.Replace(existing, valid, "invalid token\n"); err == nil {
		t.Fatal("Replace() accepted an invalid token")
	}
	if err := store.Replace(nil, valid, "replacement-token"); err == nil {
		t.Fatal("Replace() accepted a nil existing card")
	}
	if existing.Metadata.EnvironmentName != "Before" || existing.Token() != testBindToken {
		t.Fatalf("replacement failure changed open card state: %#v", existing.Metadata)
	}
	if err := existing.Close(); err != nil {
		t.Fatalf("Close(): %v", err)
	}
	if err := store.Replace(existing, valid, "replacement-token"); err == nil {
		t.Fatal("Replace() accepted a closed card")
	}
	unchanged, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatalf("Open() after rejected replacement: %v", err)
	}
	defer unchanged.Close()
	if unchanged.Metadata.EnvironmentName != "Before" || unchanged.Token() != testBindToken {
		t.Fatalf("rejected replacement changed persisted card: %#v", unchanged.Metadata)
	}
}

// An interrupted writer must never leave the Daemon with credentials from two exchanges.
func TestOpenRecoversInterruptedReplacement(t *testing.T) {
	for _, committed := range []bool{false, true} {
		phase := "before metadata commit"
		if committed {
			phase = "after metadata commit"
		}
		t.Run(phase, func(t *testing.T) {
			store := newTestStore(t)
			dir := createTestCard(t, store, testEnvironmentID, "Before")
			pending := filepath.Join(dir, pendingReplacement)
			if err := makePrivateDirectory(pending); err != nil {
				t.Fatal(err)
			}
			if err := native.WritePrivateFile(filepath.Join(pending, "previous.token"), []byte(testBindToken)); err != nil {
				t.Fatal(err)
			}
			const replacement = "replacement-token"
			if err := native.WritePrivateFile(filepath.Join(dir, tokenFile), []byte(replacement)); err != nil {
				t.Fatal(err)
			}
			data, err := json.Marshal(Metadata{StudioOrigin: "https://studio.example", DeploymentID: testDeploymentID, EnvironmentID: 9007199254740993,
				EnvironmentName: "After", StudioPublicKey: testPublicKey})
			if err != nil {
				t.Fatal(err)
			}
			metaDir, name, token := pending, "Before", testBindToken
			if committed {
				metaDir, name, token = dir, "After", replacement
			}
			if err := native.WritePrivateFile(filepath.Join(metaDir, metadataFile), data); err != nil {
				t.Fatal(err)
			}
			got, err := store.Open(name)
			if err != nil {
				t.Fatal(err)
			}
			defer got.Close()
			if got.Metadata.EnvironmentName != name || got.Token() != token {
				t.Fatal("startup read a mixed credential pair")
			}
			if _, err := os.Lstat(pending); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("replacement journal was not cleaned: %v", err)
			}
		})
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
	dir := filepath.Join(root, testDeploymentID+"."+testEnvironmentID)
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
	dir := filepath.Join(root, testDeploymentID+"."+id)
	if err := makePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	number, err := strconv.ParseInt(id, 10, 64)
	if err != nil {
		t.Fatal(err)
	}
	metadata, err := json.Marshal(Metadata{
		StudioOrigin: "https://studio.example", DeploymentID: testDeploymentID, EnvironmentID: number,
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
