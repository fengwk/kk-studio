package ide

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func documentURL(b *Bridge, view string, epoch int64) string {
	return "ws" + strings.TrimPrefix(b.URL, "http") + "/bridge/documents?viewId=" + view + "&bindingEpoch=" + strconv.FormatInt(epoch, 10)
}

func requireDocumentHandshake(t *testing.T, url string, header http.Header, status int) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, response, err := websocket.Dial(ctx, url, &websocket.DialOptions{HTTPHeader: header})
	if conn != nil {
		_ = conn.CloseNow()
	}
	if err == nil || response == nil || response.StatusCode != status {
		t.Fatalf("document handshake did not reject with HTTP %d", status)
	}
}

func dialDocuments(t *testing.T, b *Bridge, opened *protocol.IdeResult) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, documentURL(b, opened.GetViewId(), opened.GetBindingEpoch()), &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": {"Bearer " + b.documentsSecret}},
	})
	if err != nil {
		t.Fatal("could not connect to managed documents")
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	return conn
}

type documentTestFrame struct {
	ID       string
	Op       string
	OK       bool
	Code     string
	Paths    []string
	Document struct {
		Path, Text, Revision string
		Dirty                bool
	}
}

func readDocumentFrame(t *testing.T, conn *websocket.Conn) documentTestFrame {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	typ, data, err := conn.Read(ctx)
	var frame documentTestFrame
	if err != nil || typ != websocket.MessageText || json.Unmarshal(data, &frame) != nil {
		t.Fatal("did not receive a JSON text frame")
	}
	return frame
}

func documentRoundTrip(t *testing.T, conn *websocket.Conn, request map[string]any) documentTestFrame {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	data, err := json.Marshal(request)
	if err != nil || conn.Write(ctx, websocket.MessageText, data) != nil {
		t.Fatal("could not send document request")
	}
	frame := readDocumentFrame(t, conn)
	if frame.ID != request["id"] {
		t.Fatal("document reply carried a different request ID")
	}
	return frame
}

func requireDocumentDisconnected(t *testing.T, conn *websocket.Conn) websocket.StatusCode {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_, _, err := conn.Read(ctx)
	if err == nil || ctx.Err() != nil {
		t.Fatal("retired document connection stayed live")
	}
	return websocket.CloseStatus(err)
}

func TestDocumentBridgeHandshakeAndFrameBoundaries(t *testing.T) {
	f := newExpiryFixture(t)
	opened, _ := f.openRoot()
	endpoint := documentURL(f.bridge, opened.GetViewId(), opened.GetBindingEpoch())
	auth := http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}
	requireDocumentHandshake(t, endpoint, nil, http.StatusUnauthorized)
	requireDocumentHandshake(t, endpoint, http.Header{"Authorization": {"Bearer " + f.bridge.Secret}}, http.StatusUnauthorized)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for _, route := range []struct{ method, path string }{
		{http.MethodGet, "/bridge/stream"},
		{http.MethodPost, "/bridge/result"},
		{http.MethodPost, "/bridge/documents"},
		{http.MethodGet, "/missing"},
	} {
		req, err := http.NewRequestWithContext(ctx, route.method, f.bridge.URL+route.path, nil)
		if err != nil {
			t.Fatal("could not construct Bridge route test request")
		}
		req.Header = auth.Clone()
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal("could not reach the loopback Bridge")
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("document credential was not rejected by %s %s: HTTP %d", route.method, route.path, resp.StatusCode)
		}
	}
	requireDocumentHandshake(t, endpoint+"&bindingEpoch=1", auth, http.StatusBadRequest)
	requireDocumentHandshake(t, endpoint, http.Header{"Authorization": auth["Authorization"], "Origin": {f.bridge.URL}}, http.StatusForbidden)
	// Bridge assignment alone (for the legacy host stream) is not Service authorization.
	f.bridge.Assign(expiryTestSiblingID, 1, "")
	requireDocumentHandshake(t, documentURL(f.bridge, expiryTestSiblingID, 1), auth, http.StatusGone)
	for _, test := range []struct {
		name string
		typ  websocket.MessageType
		data []byte
	}{
		{"binary", websocket.MessageBinary, []byte(`{"id":"1","op":"list"}`)},
		{"invalid UTF-8", websocket.MessageText, []byte{0xff}},
		{"oversized", websocket.MessageText, make([]byte, bridgeDocumentMaxFrame+1)},
	} {
		t.Run(test.name, func(t *testing.T) {
			conn := dialDocuments(t, f.bridge, opened)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			// Write owns the deadline; sampling ctx.Err after it returns races the timer.
			err := conn.Write(ctx, test.typ, test.data)
			cancel()
			if err != nil {
				t.Fatalf("write document frame: %v", err)
			}
			status := requireDocumentDisconnected(t, conn)
			if len(test.data) > bridgeDocumentMaxFrame && status != websocket.StatusMessageTooBig {
				t.Fatalf("oversized frame close status = %d, want 1009", status)
			}
		})
	}
}

func TestDocumentBridgeSharesDraftAcrossViewsAndFencesReleasedEpoch(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	command := openCommandForTest(t.TempDir(), expiryTestSiblingID, expiryTestClaim2ID)
	command.ConnectionId = stringPointer("11111111-1111-4111-8111-111111111111")
	sibling := f.service.HandleCommand(context.Background(), command)
	if !sibling.GetOk() {
		t.Fatal("could not open sibling view")
	}
	old, other := dialDocuments(t, f.bridge, opened), dialDocuments(t, f.bridge, sibling)
	disconnected := dialDocuments(t, f.bridge, opened)
	if list := documentRoundTrip(t, disconnected, map[string]any{"id": "open", "op": "list"}); !list.OK {
		t.Fatal("second socket on the binding could not use its own request IDs")
	}
	if err := disconnected.Close(websocket.StatusNormalClosure, ""); err != nil {
		t.Fatal("client disconnect did not complete")
	}
	parallel := dialDocuments(t, f.bridge, opened)
	// Workspace roots are not access boundaries. This file is outside both.
	file := filepath.Join(t.TempDir(), "shared.txt")
	if err := os.WriteFile(file, []byte("base\n"), 0600); err != nil {
		t.Fatal(err)
	}
	first := documentRoundTrip(t, old, map[string]any{"id": "open", "op": "open", "path": file})
	second := documentRoundTrip(t, other, map[string]any{"id": "open", "op": "open", "path": file})
	if reply := documentRoundTrip(t, parallel, map[string]any{"id": "open", "op": "open", "path": file}); !reply.OK || reply.Document != first.Document {
		t.Fatal("reconnected socket on the same binding did not share the document")
	}
	if !first.OK || !second.OK || first.Document.Revision == "" || first.Document.Revision != second.Document.Revision || first.Document.Text != "base\n" {
		t.Fatal("views did not open the same document snapshot")
	}
	edit := documentRoundTrip(t, old, map[string]any{"id": "edit", "op": "edit", "path": first.Document.Path,
		"revision": first.Document.Revision, "text": "draft\n", "edits": []map[string]any{{"start": 0, "end": 4, "text": "draft"}}})
	change := readDocumentFrame(t, other)
	parallelChange := readDocumentFrame(t, parallel)
	if !edit.OK || !edit.Document.Dirty || change.Op != "change" || change.Document != edit.Document ||
		parallelChange.Op != "change" || parallelChange.Document != edit.Document || edit.Document.Text != "draft\n" {
		t.Fatal("committed draft was not shared with the sibling subscriber")
	}
	ctx := context.Background()
	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: stringPointer(opened.GetEventNodeId()),
		ConnectionId: stringPointer(opened.GetConnectionId()), ExpectedDaemonInstanceId: stringPointer(f.service.daemonInstance),
	}
	if result := f.service.HandleCommand(ctx, release); !result.GetOk() {
		t.Fatal("could not release the old binding")
	}
	requireDocumentDisconnected(t, old)
	requireDocumentDisconnected(t, parallel)
	auth := http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}
	requireDocumentHandshake(t, documentURL(f.bridge, opened.GetViewId(), opened.GetBindingEpoch()), auth, http.StatusGone)
	if list := documentRoundTrip(t, other, map[string]any{"id": "list", "op": "list"}); !list.OK || len(list.Paths) != 1 || list.Paths[0] != edit.Document.Path {
		t.Fatal("old binding release affected the sibling or discarded the draft")
	}
	resume := openCommandForTest(root, opened.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ConnectionId = stringPointer("22222222-2222-4222-8222-222222222222")
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	rebound := f.service.HandleCommand(ctx, resume)
	if !rebound.GetOk() || rebound.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatal("could not rebind the view")
	}
	requireDocumentHandshake(t, documentURL(f.bridge, opened.GetViewId(), opened.GetBindingEpoch()), auth, http.StatusGone)
	fresh := dialDocuments(t, f.bridge, rebound)
	if reply := documentRoundTrip(t, fresh, map[string]any{"id": "open", "op": "open", "path": file}); !reply.OK || reply.Document != edit.Document {
		t.Fatal("rebound view did not receive the retained shared draft")
	}
	if contents, err := os.ReadFile(file); err != nil || string(contents) != "base\n" {
		t.Fatal("editing a shared draft wrote to the workspace file")
	}
}

func TestDocumentBridgeFencesLiveSocketsWhileRebinding(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	old := dialDocuments(t, f.bridge, opened)
	if reply := documentRoundTrip(t, old, map[string]any{"id": "list", "op": "list"}); !reply.OK {
		t.Fatal("current binding cannot list drafts")
	}
	resume := openCommandForTest(root, opened.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	registered, proceed := make(chan struct{}), make(chan struct{})
	f.manager.registerHook = func() { close(registered); <-proceed }
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	result := make(chan *protocol.IdeResult, 1)
	go func() { result <- f.service.HandleCommand(ctx, resume) }()
	func() {
		defer close(proceed)
		select {
		case <-registered:
		case <-ctx.Done():
			t.Fatal("resume did not reach native registration")
		}
		requireDocumentDisconnected(t, old)
		requireDocumentHandshake(t, documentURL(f.bridge, opened.GetViewId(), opened.GetBindingEpoch()),
			http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}, http.StatusGone)
	}()
	select {
	case rebound := <-result:
		if !rebound.GetOk() || rebound.GetBindingEpoch() <= opened.GetBindingEpoch() {
			t.Fatal("same-connection resume failed")
		}
		fresh := dialDocuments(t, f.bridge, rebound)
		if reply := documentRoundTrip(t, fresh, map[string]any{"id": "list", "op": "list"}); !reply.OK {
			t.Fatal("rebound connection could not list drafts")
		}
	case <-ctx.Done():
		t.Fatal("resume did not converge")
	}
}

func TestDocumentBridgeRevocationDoesNotWaitForViewCleanup(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	f.host(opened, root, cleanSnapshot())
	conn := dialDocuments(t, f.bridge, opened)
	if reply := documentRoundTrip(t, conn, map[string]any{"id": "1", "op": "list"}); !reply.OK {
		t.Fatal("current binding cannot list drafts")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	result := make(chan *protocol.IdeResult, 1)
	func() {
		defer f.service.viewLocks.Lock(opened.GetViewId())()
		go func() {
			result <- f.service.HandleCommand(ctx, viewCommandForTest(protocol.IdeAction_REVOKE_VIEW_ACCESS, opened, false))
		}()
		requireDocumentDisconnected(t, conn)
		requireDocumentHandshake(t, documentURL(f.bridge, opened.GetViewId(), opened.GetBindingEpoch()),
			http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}, http.StatusGone)
	}()
	select {
	case reply := <-result:
		if !reply.GetOk() {
			t.Fatal("revocation cleanup failed")
		}
	case <-ctx.Done():
		t.Fatal("revocation cleanup did not converge")
	}
}

func TestDocumentBridgeBindingExpiresBeforeDeferredCleanup(t *testing.T) {
	f := newExpiryFixture(t)
	opened, _ := f.openRoot()
	conn := dialDocuments(t, f.bridge, opened)
	if reply := documentRoundTrip(t, conn, map[string]any{"id": "1", "op": "list"}); !reply.OK {
		t.Fatal("current binding cannot list drafts")
	}
	f.clock.Advance(viewLeaseDuration / 2)
	f.service.mu.Lock()
	view := f.service.views[opened.GetViewId()]
	f.service.mu.Unlock()
	f.service.deferUnknownOutcome(view)
	f.clock.Advance(viewLeaseDuration / 2)
	requireDocumentDisconnected(t, conn)
	if f.service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatal("authority deadline also closed the deferred view")
	}
	requireDocumentHandshake(t, documentURL(f.bridge, opened.GetViewId(), opened.GetBindingEpoch()), http.Header{"Authorization": {"Bearer " + f.bridge.documentsSecret}}, http.StatusGone)
}

func TestDocumentBridgeProtectsPrivatePathsAndAllowsManagedWorktree(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	conn := dialDocuments(t, f.bridge, opened)
	workspace := filepath.Join(f.cfg.DataDir, "workspaces", "9007199254740993")
	worktreeFile := filepath.Join(workspace, "threads", "9007199254740994", "file.txt")
	control := filepath.Join(workspace, "repo.git", "config")
	private := filepath.Join(root, ".kk-studio", "temp", "private.txt")
	state := filepath.Join(f.cfg.DataDir, "ide", "documents", "probe.txt")
	for _, file := range []string{worktreeFile, control, private, state} {
		if err := os.MkdirAll(filepath.Dir(file), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(file, []byte("fixture\n"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if result := documentRoundTrip(t, conn, map[string]any{"id": "public", "op": "open", "path": worktreeFile}); !result.OK || result.Document.Text != "fixture\n" {
		t.Fatal("regular managed worktree file was not available")
	}
	denied := []string{control, private, state}
	if runtime.GOOS != "windows" {
		alias := filepath.Join(root, "alias.txt")
		if err := os.Symlink(state, alias); err != nil {
			t.Fatal(err)
		}
		denied = append(denied, alias)
		managedAlias := filepath.Join(root, "managed-alias.txt")
		if err := os.Symlink(worktreeFile, managedAlias); err != nil {
			t.Fatal(err)
		}
		canonical, err := filepath.EvalSymlinks(worktreeFile)
		if err != nil {
			t.Fatal(err)
		}
		if result := documentRoundTrip(t, conn, map[string]any{"id": "alias", "op": "open", "path": managedAlias}); !result.OK || result.Document.Path != canonical {
			t.Fatal("public alias did not resolve to the canonical managed document")
		}
	}
	for i, file := range denied {
		reply := documentRoundTrip(t, conn, map[string]any{"id": strconv.Itoa(i), "op": "open", "path": file})
		if reply.OK || reply.Code != "INVALID" || reply.Document.Path != "" || reply.Document.Text != "" {
			t.Fatal("document proxy did not redact forbidden content and path")
		}
	}
	if reply := documentRoundTrip(t, conn, map[string]any{"id": "0", "op": "list"}); reply.OK || reply.Code != "INVALID" {
		t.Fatal("a rejected request ID was reusable on the same connection")
	}
	if reply := documentRoundTrip(t, conn, map[string]any{"id": "dir", "op": "open", "path": root}); reply.OK || reply.Code != "UNSUPPORTED" {
		t.Fatal("ordinary directories were not rejected as unsupported")
	}
	if reply := documentRoundTrip(t, conn, map[string]any{"id": "spoof", "op": "list", "viewId": expiryTestSiblingID, "bindingEpoch": "1"}); reply.OK || reply.Code != "INVALID" {
		t.Fatal("the request was allowed to supply its own binding")
	}
}

func TestDocumentServiceWithoutDataDirectoryDoesNotCreateState(t *testing.T) {
	t.Chdir(t.TempDir())
	s, err := NewService(config.DaemonConfig{}, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close(context.Background())
	if _, err := os.Stat("ide"); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("startup without a data directory touched relative IDE state")
	}
}
