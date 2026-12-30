//go:build linux || darwin

package documents

import (
	"os"
	"path/filepath"
	"testing"
)

func TestAliasesShareAuthorityAndNeverWriteAmbiguousFiles(t *testing.T) {
	h, path, _, private := fixture(t, "base")
	a, _ := connect(h, "A")
	defer a.Close()
	b, events := connect(h, "B")
	defer b.Close()
	link, sym := path+".hard", path+".sym"
	must(t, os.Link(path, link))
	must(t, os.Symlink(path, sym))
	base := openDoc(t, a, "open", path)
	if openDoc(t, b, "hard", link) != base || openDoc(t, b, "sym", sym) != base {
		t.Fatal("aliases did not resolve to the same canonical subscription")
	}
	expect(t, call(b, "alias-operation", "edit", sym, replace(base, 4, "not canonical")), "UNAVAILABLE")
	draft := *expect(t, call(a, "edit", "edit", path, replace(base, 4, "draft")), "").Document
	if push := nextChange(t, events); push.Document != draft {
		t.Fatal("alias subscribers did not share the draft")
	}
	noChange(t, events)
	expect(t, call(a, "unsafe", "save", path, map[string]any{"revision": draft.Revision}), "UNSUPPORTED")
	if readFile(t, path) != "base" || readFile(t, link) != "base" {
		t.Fatal("unsafe save changed the hard-linked file")
	}

	other := path + ".other"
	writeFile(t, other, "other")
	otherDoc := openDoc(t, b, "other", other)
	must(t, os.Remove(path))
	must(t, os.Link(other, path))
	disk := expect(t, call(a, "disk", "disk", path, nil), "").Disk
	conflict := nextChange(t, events).Document
	if disk.Text != otherDoc.Text || !conflict.Conflict || conflict.Text != draft.Text {
		t.Fatal("colliding file identities did not preserve both authorities")
	}
	expect(t, call(a, "ambiguous-revert", "revert", path, map[string]any{"revision": conflict.Revision, "digest": disk.Digest}), "DISK_CHANGED")

	sealed := filepath.Join(private, "private.txt")
	writeFile(t, sealed, "not collaborative")
	must(t, os.Remove(sym))
	must(t, os.Symlink(sealed, sym))
	expect(t, call(b, "private-alias", "open", sym, nil), "INVALID")
	must(t, os.Remove(path))
	must(t, os.Symlink(sealed, path))
	failed := expect(t, call(a, "retargeted", "disk", path, nil), "DISK_CHANGED")
	if failed.Disk != nil || failed.Document.Text != draft.Text || !failed.Document.Conflict {
		t.Fatal("old subscription read a retargeted path or lost its draft")
	}
}
