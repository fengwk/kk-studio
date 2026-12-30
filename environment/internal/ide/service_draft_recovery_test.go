package ide

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/ide/documentstore"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestSharedDraftRecoveryAfterBindingFence(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unavailable on this platform")
	}
	for _, action := range []string{"expiry", "revocation"} {
		t.Run(action, func(t *testing.T) {
			f := newExpiryFixture(t)
			opened, root := f.openRoot()
			viewID, epoch := opened.GetViewId(), opened.GetBindingEpoch()
			conn := dialDocuments(t, f.bridge, opened)
			// The authorized environment, not the current workspace root, owns shared drafts.
			file := filepath.Join(t.TempDir(), "shared.txt")
			const disk, draft = "\ufeffbase\r\n", "draft\r\n第二行\n"
			if err := os.WriteFile(file, []byte(disk), 0600); err != nil {
				t.Fatal(err)
			}
			base := documentRoundTrip(t, conn, map[string]any{"id": "open", "op": "open", "path": file})
			if !base.OK || base.Document.Text != "base\r\n" {
				t.Fatal("shared base did not open")
			}
			edit := documentRoundTrip(t, conn, map[string]any{"id": "edit", "op": "edit", "path": base.Document.Path,
				"revision": base.Document.Revision, "text": draft, "edits": []map[string]any{{"start": 0, "end": 6, "text": draft}}})
			if !edit.OK || !edit.Document.Dirty || edit.Document.Text != draft {
				t.Fatal("shared draft was not confirmed")
			}

			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			const hostID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
			response, reader := openManualBridgeStream(t, ctx, f.bridge, viewID, hostID, opened.GetDirectory())
			defer response.Body.Close()
			done := make(chan *protocol.IdeResult, 1)
			go func() {
				if action == "expiry" {
					f.clock.Advance(viewLeaseDuration)
					done <- nil
				} else {
					done <- f.service.HandleCommand(ctx, viewCommandForTest(protocol.IdeAction_REVOKE_VIEW_ACCESS, opened, false))
				}
			}()
			var command struct{ ID, Op string }
			if err := json.NewDecoder(reader).Decode(&command); err != nil || command.Op != "snapshot" || command.ID == "" {
				t.Fatalf("did not receive snapshot request after binding fence: %v", err)
			}
			requireDocumentDisconnected(t, conn)
			requireDocumentHandshake(t, documentURL(f.bridge, viewID, epoch), http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}, http.StatusGone)

			native := filepath.Join(root, "native.txt")
			snapshot := map[string]any{"ok": true, "complete": true, "omitted": 0, "documents": []map[string]string{
				{"path": edit.Document.Path, "revision": edit.Document.Revision}, {"path": native, "text": "native\n"},
			}}
			if status := postBridge(t, f.bridge, "/bridge/result", bridgeTestResultBody(command.ID, viewID, epoch, hostID, snapshot)); status != http.StatusNoContent {
				t.Fatalf("draft-only bridge reply did not receive an empty acknowledgment: %d", status)
			}
			select {
			case got := <-done:
				if action == "revocation" && !got.GetOk() {
					t.Fatalf("revocation cleanup failed: %v", got)
				}
			case <-ctx.Done():
				t.Fatal("recovery did not finish")
			}
			f.requireReclaimed(viewID)
			backup, err := ReadRecoveryBackup(f.cfg, viewID, defaultRecoveryQuota)
			want := []RecoveryDocument{{Path: edit.Document.Path, Text: draft}, {Path: native, Text: "native\n"}}
			if err != nil || backup == nil || !backup.Complete || backup.BindingEpoch != strconv.FormatInt(epoch, 10) || !slices.Equal(backup.Documents, want) {
				t.Fatalf("did not persist the exact shared and native drafts: %v", err)
			}
			stored, err := f.service.documents.store.Read(edit.Document.Path)
			if err != nil || !stored.Dirty || strconv.FormatUint(stored.Revision, 10) != edit.Document.Revision || string(stored.Draft) != "\ufeff"+draft {
				t.Fatal("recovery changed the authoritative shared draft")
			}
			if data, err := os.ReadFile(file); err != nil || string(data) != disk {
				t.Fatal("recovery changed the source file")
			}
		})
	}
}

func TestSharedDraftRecoveryRejectsInsufficientEvidence(t *testing.T) {
	for _, name := range []string{"stale", "other path", "missing", "clean", "private alias", "incomplete", "uncertain response", "merged quota", "disk quota"} {
		t.Run(name, func(t *testing.T) {
			if name == "private alias" && runtime.GOOS == "windows" {
				t.Skip("creating symlinks on Windows may require privileges")
			}
			if name == "disk quota" && !recoveryDirectorySyncSupported {
				t.Skip("durable recovery publication is unavailable on this platform")
			}
			f := newExpiryFixtureWithQuota(t, 1024)
			opened, root := f.openRoot()
			viewID := opened.GetViewId()
			f.seedPreviousBackup(opened, root)
			path, err := recoveryPath(f.cfg, viewID)
			if err != nil {
				t.Fatal(err)
			}
			before, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			store := f.service.documents.store
			text, native := "shared draft", "native draft"
			if name == "merged quota" {
				// Each document fits alone, and the decoded sum fits, but the merged JSON does not.
				text, native = strings.Repeat("\n", 400), strings.Repeat("n", 250)
			} else if name == "disk quota" {
				// The compact host JSON fits; the on-disk JSON encoding and metadata do not.
				text = strings.Repeat("&", 170)
			}
			shared := seedSharedRecoveryDocument(t, store, filepath.Join(t.TempDir(), "shared.txt"), text)
			ref := map[string]string{"path": shared.Path, "revision": strconv.FormatUint(shared.Revision, 10)}
			snapshot := map[string]any{"complete": true, "documents": []map[string]string{{"path": filepath.Join(root, "native.txt"), "text": native}, ref}}
			switch name {
			case "stale":
				if _, err := store.Update(context.Background(), shared.Path, shared.Revision, []byte("newer draft"), nil); err != nil {
					t.Fatal(err)
				}
			case "other path":
				other := seedSharedRecoveryDocument(t, store, filepath.Join(root, "other.txt"), "another draft")
				ref["path"] = other.Path // Neither the revision's owner nor the target's latest text may be substituted.
			case "missing":
				ref["path"] = filepath.Join(filepath.Dir(shared.Path), "untracked.txt")
				if err := os.WriteFile(ref["path"], []byte("on disk only"), 0600); err != nil {
					t.Fatal(err)
				}
			case "clean":
				clean := seedSharedRecoveryDocument(t, store, filepath.Join(root, "clean.txt"), "")
				ref["path"], ref["revision"] = clean.Path, strconv.FormatUint(clean.Revision, 10)
			case "private alias":
				if err := os.Remove(shared.Path); err != nil {
					t.Fatal(err)
				}
				private := filepath.Join(f.cfg.DataDir, "private.txt")
				if err := os.WriteFile(private, []byte("private"), 0600); err != nil {
					t.Fatal(err)
				}
				if err := os.Symlink(private, shared.Path); err != nil {
					t.Fatal(err)
				}
				if _, err := store.Read(shared.Path); err != nil || store.AllowsPath(shared.Path) {
					t.Fatal("fixture must retain an exact Store entry that is no longer allowed")
				}
			case "incomplete":
				snapshot["complete"], snapshot["omitted"] = false, 1
			case "uncertain response":
				snapshot["code"] = "UNCERTAIN" // Even a simultaneous ok=true cannot make this proof complete.
			}
			f.host(opened, root, snapshot)
			f.clock.Advance(viewLeaseDuration)
			f.requireDeferred(viewID)
			if after, err := os.ReadFile(path); err != nil || !bytes.Equal(before, after) {
				t.Fatal("rejected evidence overwrote the previous recovery record")
			}
			if name == "missing" {
				if _, err := store.Read(ref["path"]); !os.IsNotExist(err) {
					t.Fatal("recovery opened an untracked source file")
				}
			}
			requireDocumentHandshake(t, documentURL(f.bridge, viewID, opened.GetBindingEpoch()), http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}, http.StatusGone)
		})
	}
}

func seedSharedRecoveryDocument(t *testing.T, store *documentstore.Store, path, draft string) documentstore.Document {
	t.Helper()
	if err := os.WriteFile(path, []byte("base\n"), 0600); err != nil {
		t.Fatal(err)
	}
	document, err := store.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if draft != "" {
		document, err = store.Update(context.Background(), document.Path, document.Revision, []byte(draft), nil)
		if err != nil {
			t.Fatal(err)
		}
	}
	return document
}
