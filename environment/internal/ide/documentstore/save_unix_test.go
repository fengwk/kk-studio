//go:build linux || darwin

package documentstore

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	"golang.org/x/sys/unix"
)

func TestSaveThroughAliasPreservesModeAndSymlink(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	alias := path + ".alias"
	requireError(t, os.Symlink(filepath.Base(path), alias), nil)
	requireError(t, os.Chmod(path, 0640), nil)
	base := open(t, s, alias)
	if base.Path != path || open(t, s, path).Revision != base.Revision {
		t.Fatal("alias opened a separate document")
	}
	d := update(t, s, base, "\xef\xbb\xbfnew\r\nlast", nil)
	saved := must(t, func() (Document, error) { return s.Save(path, d.Revision) })
	if saved.Dirty || !bytes.Equal(saved.Base, d.Draft) || saved.Revision <= d.Revision {
		t.Fatal("save did not advance the base")
	}
	info := must(t, func() (os.FileInfo, error) { return os.Stat(path) })
	if info.Mode().Perm() != 0640 {
		t.Fatalf("mode = %v", info.Mode())
	}
	if got := must(t, func() (string, error) { return os.Readlink(alias) }); got != filepath.Base(path) {
		t.Fatal("symlink was changed")
	}
	if after := open(t, restart(t, s, dir), alias); after.Dirty || !bytes.Equal(after.Base, d.Draft) {
		t.Fatal("save not recovered")
	}
}

func TestProtectHardlinksReadOnlyAndRetargetedAlias(t *testing.T) {
	s, _, path := fixture(t, 4096)
	alias, link, other := path+".alias", path+".hard", path+".other"
	requireError(t, os.Link(path, link), nil)
	requireError(t, os.Symlink(path, alias), nil)
	d := update(t, s, open(t, s, alias), "draft", nil)
	if hard := open(t, s, link); hard.Path != d.Path || hard.Revision != d.Revision {
		t.Fatal("hardlink opened a separate document")
	}
	_, err := s.Save(path, d.Revision)
	requireError(t, err, ErrUnsafeSave)
	left := must(t, func() (os.FileInfo, error) { return os.Stat(path) })
	right := must(t, func() (os.FileInfo, error) { return os.Stat(link) })
	if !os.SameFile(left, right) {
		t.Fatal("save split hardlinks")
	}
	requireError(t, os.Remove(link), nil)
	requireError(t, os.Chmod(path, 0444), nil)
	_, err = s.Save(path, d.Revision)
	requireError(t, err, ErrUnsafeSave)
	requireError(t, os.WriteFile(other, []byte("other"), 0600), nil)
	requireError(t, os.Remove(alias), nil)
	requireError(t, os.Symlink(other, alias), nil)
	if got := open(t, s, alias); got.Path != other || string(got.Base) != "other" || got.Dirty {
		t.Fatal("retargeted alias resolved to old draft")
	}
	if got := open(t, s, path); got.Revision != d.Revision || string(got.Draft) != "draft" {
		t.Fatal("lost old draft")
	}
	fifo := path + ".fifo"
	requireError(t, unix.Mkfifo(fifo, 0600), nil)
	_, err = s.Open(fifo)
	requireError(t, err, ErrNotRegular)
}

func TestDiskPublishedButDraftCleanupFailed(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "draft", nil)
	restore := blockPublication(t, dir)
	_, err := s.Save(path, d.Revision)
	requireError(t, err, ErrUncertain)
	restore()
	s = restart(t, s, dir)
	confirmed := open(t, s, path)
	data, digest, err := s.ReadDisk(path)
	requireError(t, err, nil)
	if !confirmed.Dirty || confirmed.Revision != d.Revision || !bytes.Equal(data, d.Draft) {
		t.Fatal("interrupted save did not preserve recovery state")
	}
	_, err = s.Save(path, d.Revision)
	requireError(t, err, ErrDiskChanged)
	must(t, func() (Document, error) { return s.Revert(path, d.Revision, digest) })
}
