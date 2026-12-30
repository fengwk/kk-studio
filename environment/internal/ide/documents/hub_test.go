package documents

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/ide/documentstore"
)

var testLimits = documentstore.Limits{MaxTextBytes: documentstore.MaxTextBytes, MaxStateBytes: 8 << 20}

func fixture(t *testing.T, text string) (*Hub, string, string, string) {
	t.Helper()
	root, err := filepath.EvalSymlinks(t.TempDir())
	must(t, err)
	private, path := filepath.Join(root, "daemon"), filepath.Join(root, "file.txt")
	must(t, os.Mkdir(private, 0700))
	state := filepath.Join(private, "documents")
	writeFile(t, path, text)
	return restart(t, state, private), path, state, private
}

func restart(t *testing.T, state, private string) *Hub {
	t.Helper()
	s, err := documentstore.New(state, testLimits, private)
	must(t, err)
	return New(s)
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func writeFile(t *testing.T, path, text string) {
	t.Helper()
	must(t, os.WriteFile(path, []byte(text), 0600))
}

func readFile(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	must(t, err)
	return string(data)
}

func connect(h *Hub, id string) (*Client, <-chan []byte) {
	changes := make(chan []byte, 16)
	c := h.Connect(context.Background(), id, func(raw []byte) bool {
		select {
		case changes <- raw:
			return true
		default:
			return false
		}
	})
	return c, changes
}

func call(c *Client, id, op, path string, fields map[string]any) reply {
	m := map[string]any{"id": id, "op": op}
	if path != "" {
		m["path"] = path
	}
	for key, value := range fields {
		m[key] = value
	}
	var r reply
	if err := json.Unmarshal(c.Request(context.Background(), encode(m)), &r); err != nil {
		panic(err)
	}
	if r.ID != id {
		panic("uncorrelated reply")
	}
	return r
}

func expect(t *testing.T, r reply, code string) reply {
	t.Helper()
	if r.Code != code || r.OK != (code == "") {
		t.Fatalf("reply code = %q, ok = %v; want %q", r.Code, r.OK, code)
	}
	return r
}

func openDoc(t *testing.T, c *Client, id, path string) document {
	t.Helper()
	return *expect(t, call(c, id, "open", path, nil), "").Document
}

func replace(d document, end int, text string) map[string]any {
	return map[string]any{"revision": d.Revision, "text": text, "edits": []edit{{Start: 0, End: end, Text: text}}}
}

func nextChange(t *testing.T, ch <-chan []byte) change {
	t.Helper()
	select {
	case raw := <-ch:
		var value change
		must(t, json.Unmarshal(raw, &value))
		if value.Op != "change" {
			t.Fatal("wrong event kind")
		}
		return value
	case <-time.After(5 * time.Second):
		t.Fatal("no change published")
		return change{}
	}
}

func noChange(t *testing.T, ch <-chan []byte) {
	t.Helper()
	select {
	case <-ch:
		t.Fatal("unexpected change")
	default:
	}
}

func TestConcurrentCASWithUTF16AndRestart(t *testing.T) {
	h, path, state, private := fixture(t, bom+"A😀\r\n")
	a, eventsA := connect(h, "A")
	b, eventsB := connect(h, "B")
	base := openDoc(t, a, "open", path)
	if base != openDoc(t, b, "open", path) || base.Text != "A😀\r\n" || base.Dirty {
		t.Fatal("wrong base")
	}
	expect(t, call(a, "split", "edit", path, map[string]any{
		"revision": base.Revision, "text": "Ax\r\n", "edits": []edit{{1, 2, "x"}},
	}), "INVALID")
	expect(t, call(a, "disagree", "edit", path, map[string]any{
		"revision": base.Revision, "text": "Ay\r\n", "edits": []edit{{1, 3, "x"}},
	}), "INVALID")
	start, doneA, doneB := make(chan struct{}), make(chan reply, 1), make(chan reply, 1)
	attempt := func(c *Client, done chan<- reply, text string) {
		<-start
		done <- call(c, "edit", "edit", path, map[string]any{
			"revision": base.Revision, "text": "A" + text + "\r\n", "edits": []edit{{1, 3, text}},
		})
	}
	go attempt(a, doneA, "甲")
	go attempt(b, doneB, "乙")
	close(start)
	winner, loser, winnerEvents, loserEvents := <-doneA, <-doneB, eventsA, eventsB
	if !winner.OK {
		winner, loser, winnerEvents, loserEvents = loser, winner, loserEvents, winnerEvents
	}
	got := *expect(t, winner, "").Document
	stale := *expect(t, loser, "STALE").Document
	push := nextChange(t, loserEvents)
	if got != stale || push.Document != got || push.BaseRevision != base.Revision || !slices.Equal(push.Edits, []edit{{1, 3, string([]rune(got.Text)[1])}}) || !got.Dirty {
		t.Fatal("reply, broadcast and CAS winner disagree")
	}
	noChange(t, winnerEvents)
	noChange(t, loserEvents)
	if readFile(t, path) != bom+base.Text {
		t.Fatal("draft changed disk before save")
	}
	expect(t, call(a, "close", "close", path, nil), "")
	a.Close()
	b.Close()

	h = restart(t, state, private)
	c, events := connect(h, "new")
	defer c.Close()
	if paths := expect(t, call(c, "list", "list", "", nil), "").Paths; !slices.Equal(*paths, []string{path}) {
		t.Fatal("dirty list did not survive restart")
	}
	if openDoc(t, c, "open", path) != got {
		t.Fatal("successfully acknowledged draft did not survive restart")
	}
	if r := expect(t, call(c, "stale-save", "save", path, map[string]any{"revision": base.Revision}), "STALE"); *r.Document != got {
		t.Fatal("stale save did not return authority")
	}
	saved := *expect(t, call(c, "save", "save", path, map[string]any{"revision": got.Revision}), "").Document
	if saved.Dirty || saved.Revision == got.Revision || readFile(t, path) != bom+got.Text {
		t.Fatal("save did not publish the original BOM and full draft")
	}
	if clean := *expect(t, call(c, "save-again", "save", path, map[string]any{"revision": saved.Revision}), "").Document; clean != saved {
		t.Fatal("unchanged save created a new revision")
	}
	noChange(t, events)
	c.Close()
	if _, err := h.store.Read(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("last unsubscribe retained a clean snapshot")
	}
	h = restart(t, state, private)
	final, _ := connect(h, "final")
	defer final.Close()
	if paths := expect(t, call(final, "list", "list", "", nil), "").Paths; paths == nil || len(*paths) != 0 {
		t.Fatal("durably saved draft remained listed")
	}
	reopened := openDoc(t, final, "open", path)
	oldRev, err := strconv.ParseUint(saved.Revision, 10, 64)
	must(t, err)
	newRev, err := strconv.ParseUint(reopened.Revision, 10, 64)
	must(t, err)
	if newRev <= oldRev || reopened.Text != got.Text || reopened.Dirty {
		t.Fatal("restart lost disk content or reused a revision")
	}
}

func TestExternalChangesNotifyAndPreserveAmbiguity(t *testing.T) {
	h, path, _, _ := fixture(t, bom+"old")
	a, eventsA := connect(h, "A")
	defer a.Close()
	b, eventsB := connect(h, "B")
	defer b.Close()
	base := openDoc(t, a, "open", path)
	openDoc(t, b, "open", path)
	writeFile(t, path, bom+"new")
	// No requests follow the disk write until the idle observer has notified both peers.
	clean := nextChange(t, eventsA)
	if clean.BaseRevision != base.Revision || clean.Document.Text != "new" || clean.Document.Dirty || clean.Document.Conflict || nextChange(t, eventsB).Document != clean.Document {
		t.Fatal("clean external change did not reload and notify")
	}
	oldDisk := expect(t, call(a, "old-disk", "disk", path, nil), "").Disk
	draft := *expect(t, call(a, "edit", "edit", path, replace(clean.Document, 3, "mine")), "").Document
	nextChange(t, eventsB)
	writeFile(t, path, bom+"mine") // Same bytes as draft do not prove our save succeeded.
	disk := expect(t, call(a, "disk", "disk", path, nil), "").Disk
	e := nextChange(t, eventsA)
	want := sha256.Sum256([]byte(bom + "mine"))
	if disk.Text != "mine" || disk.Digest != hex.EncodeToString(want[:]) || e.BaseRevision != draft.Revision || !e.Document.Dirty || !e.Document.Conflict || e.Document.Text != draft.Text || nextChange(t, eventsB).Document != e.Document {
		t.Fatal("disk conflict did not preserve both versions and notify")
	}
	revision := e.Document.Revision
	blocked := expect(t, call(a, "save", "save", path, map[string]any{"revision": revision}), "DISK_CHANGED")
	if *blocked.Document != e.Document {
		t.Fatal("conflicting save did not return the retained draft")
	}
	expect(t, call(a, "wrong-digest", "revert", path, map[string]any{"revision": revision, "digest": oldDisk.Digest}), "DISK_CHANGED")
	accepted := *expect(t, call(a, "revert", "revert", path, map[string]any{"revision": revision, "digest": disk.Digest}), "").Document
	if accepted.Dirty || accepted.Conflict || accepted.Text != disk.Text || nextChange(t, eventsB).Document != accepted {
		t.Fatal("explicit revert did not accept the confirmed bytes")
	}
	noChange(t, eventsA)
}

func TestPublicationFailureDoesNotAcknowledgeOrNotify(t *testing.T) {
	h, path, state, _ := fixture(t, "base")
	a, _ := connect(h, "A")
	defer a.Close()
	b, events := connect(h, "B")
	defer b.Close()
	base := openDoc(t, a, "open", path)
	openDoc(t, b, "open", path)
	backup := state + ".backup"
	must(t, os.Rename(state, backup))
	writeFile(t, state, "not a directory")
	expect(t, call(a, "fail", "edit", path, replace(base, 4, "not published")), "UNAVAILABLE")
	noChange(t, events)
	must(t, os.Remove(state))
	must(t, os.Rename(backup, state))
	if current := openDoc(t, a, "reopen", path); current != base {
		t.Fatal("failed persistence changed document state")
	}
}

func TestConnectionCancellationAndSlowSubscriber(t *testing.T) {
	h, path, _, _ := fixture(t, "base")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a := h.Connect(ctx, "A", func([]byte) bool { return true })
	defer a.Close()
	b, _ := connect(h, "B")
	defer b.Close()
	slow := h.Connect(context.Background(), "slow", func([]byte) bool { return false })
	defer slow.Close()
	base := openDoc(t, a, "open", path)
	openDoc(t, b, "open", path)
	openDoc(t, slow, "open", path)
	cancel()
	expect(t, call(a, "old", "edit", path, replace(base, 4, "revoked")), "UNAVAILABLE")
	draft := *expect(t, call(b, "edit", "edit", path, replace(base, 4, "draft")), "").Document
	expect(t, call(slow, "old", "edit", path, replace(draft, 5, "slow")), "UNAVAILABLE")
	expect(t, call(b, "edit", "edit", path, replace(draft, 5, "duplicate id")), "INVALID")
	b.Close()
	h.mu.Lock()
	idle := len(h.docs) == 0 && len(h.clients) == 0 && h.watch == nil
	h.mu.Unlock()
	if !idle {
		t.Fatal("connection or watcher leaked")
	}
	c, _ := connect(h, "C")
	defer c.Close()
	if openDoc(t, c, "open", path) != draft {
		t.Fatal("dropping the last subscription lost a dirty draft")
	}
}

func TestProtocolStrictnessAndLimits(t *testing.T) {
	h, path, _, _ := fixture(t, "base")
	c, _ := connect(h, "A")
	defer c.Close()
	base := openDoc(t, c, "open", path)
	for i, raw := range []string{
		`{"id":"1","op":"open","op":"list"}`,
		`{"id":"2","op":"list"}{}`,
		`{"id":"3","op":"list","unknown":null}`,
		`{"id":"4","op":"open","path":null}`,
	} {
		var r reply
		must(t, json.Unmarshal(c.Request(context.Background(), []byte(raw)), &r))
		if r.ID != strconv.Itoa(i+1) {
			t.Fatal("invalid request lost its correlation id")
		}
		expect(t, r, "INVALID")
	}
	bad := replace(base, 4, "x")
	bad["edits"] = nil
	expect(t, call(c, "null", "edit", path, bad), "INVALID")
	bad["edits"] = []edit{{0, 2, "x"}, {1, 4, ""}}
	expect(t, call(c, "overlap", "edit", path, bad), "INVALID")
	bad["edits"] = []edit{{0, 4, "x"}}
	bad["revision"] = "0" + base.Revision
	expect(t, call(c, "revision", "edit", path, bad), "INVALID")
	for i, escape := range []string{`\ud800`, `\udc00`} {
		payload := encode(map[string]any{"id": "surrogate" + strconv.Itoa(i), "op": "edit", "path": path, "revision": base.Revision, "text": "�", "edits": []edit{{0, 4, "REPLACE"}}})
		var r reply
		must(t, json.Unmarshal(c.Request(context.Background(), []byte(strings.Replace(string(payload), "REPLACE", escape, 1))), &r))
		expect(t, r, "INVALID")
	}
	expect(t, call(c, "large", "edit", path, replace(base, 4, strings.Repeat("x", documentstore.MaxTextBytes+1))), "LIMIT")
	if current := openDoc(t, c, "reopen", path); current != base {
		t.Fatal("malformed or oversized requests changed authority")
	}
}
