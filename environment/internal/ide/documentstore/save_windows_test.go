package documentstore

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"testing"

	"golang.org/x/sys/windows"
)

func TestWindowsSaveWithDefaultInheritedPermissions(t *testing.T) {
	s, _, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "first", nil)
	d = must(t, func() (Document, error) { return s.Save(context.Background(), path, d.Revision) })
	d = update(t, s, d, "", nil)
	d = must(t, func() (Document, error) { return s.Save(context.Background(), path, d.Revision) })
	if d.Dirty || len(d.Base) != 0 {
		t.Fatal("second save did not advance the base")
	}
}

func TestWindowsSavePreservesProtectedDACL(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	// A protected, non-inherited DACL differs from a newly created sibling's.
	user := must(t, windows.GetCurrentProcessToken().GetTokenUser)
	sd := must(t, func() (*windows.SECURITY_DESCRIPTOR, error) {
		return windows.SecurityDescriptorFromString("D:P(A;;FA;;;" + user.User.Sid.String() + ")(A;;FR;;;SY)")
	})
	acl, _, err := sd.DACL()
	requireError(t, err, nil)
	requireError(t, windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, acl, nil), nil)
	readSecurity := func() (*windows.SECURITY_DESCRIPTOR, string) {
		f := must(t, func() (*os.File, error) { return os.Open(path) })
		defer f.Close()
		descriptor, text, err := security(f)
		requireError(t, err, nil)
		flags, _, err := descriptor.Control()
		requireError(t, err, nil)
		if flags&windows.SE_DACL_PROTECTED == 0 {
			t.Fatal("expected a protected DACL")
		}
		return descriptor, text
	}
	target, before := readSecurity()
	d := update(t, s, open(t, s, path), "\xef\xbb\xbfchanged\r\n", []byte{1})
	saved, err := s.Save(t.Context(), path, d.Revision)
	requireError(t, err, nil)
	if saved.Dirty || saved.Checkpoint != nil || saved.Revision <= d.Revision || !bytes.Equal(saved.Base, d.Draft) {
		t.Fatal("save did not advance base")
	}
	if _, got := readSecurity(); got != before {
		t.Fatal("security descriptor changed")
	}
	if after := open(t, restart(t, s, dir), path); after.Dirty || !bytes.Equal(after.Base, d.Draft) {
		t.Fatal("save not recovered")
	}

	// A successful DACL operation is not enough if the full descriptor differs.
	stage := must(t, func() (*os.File, error) { return createWindowsStage(filepath.Dir(path), target) })
	defer stage.Close()
	requireError(t, verifyWindowsStage(stage, target, before), nil)
	requireError(t, verifyWindowsStage(stage, target, "different"), ErrUnsafeSave)
	if info := must(t, stage.Stat); info.Size() != 0 {
		t.Fatal("descriptor checks must precede content writes")
	}
}

func TestWindowsSaveRefusesHardlinkAndStream(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "draft", nil)
	link := path + ".link"
	requireError(t, os.Link(path, link), nil)
	_, err := s.Save(context.Background(), path, d.Revision)
	requireError(t, err, ErrUnsafeSave)
	left := must(t, func() (os.FileInfo, error) { return os.Stat(path) })
	right := must(t, func() (os.FileInfo, error) { return os.Stat(link) })
	if !os.SameFile(left, right) {
		t.Fatal("hard link split")
	}
	requireError(t, os.Remove(link), nil)
	stream := path + ":metadata"
	requireError(t, os.WriteFile(stream, []byte("side data"), 0600), nil)
	_, err = s.Save(context.Background(), path, d.Revision)
	requireError(t, err, ErrUnsafeSave)
	for name, expected := range map[string][]byte{path: d.Base, stream: []byte("side data")} {
		if got := must(t, func() ([]byte, error) { return os.ReadFile(name) }); !bytes.Equal(got, expected) {
			t.Fatal("unsafe save modified file or stream")
		}
	}
	if after := open(t, restart(t, s, dir), path); !after.Dirty || after.Revision != d.Revision {
		t.Fatal("unsafe save lost draft")
	}
}
