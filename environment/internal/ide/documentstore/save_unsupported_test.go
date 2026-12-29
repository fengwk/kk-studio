//go:build darwin || windows

package documentstore

import (
	"bytes"
	"testing"
)

func TestContentChangingSaveFailsClosed(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "draft", nil)
	_, err := s.Save(path, d.Revision)
	requireError(t, err, ErrUnsafeSave)
	data, _, err := s.ReadDisk(path)
	requireError(t, err, nil)
	recovered := open(t, restart(t, s, dir), path)
	if !bytes.Equal(data, d.Base) || !recovered.Dirty || !bytes.Equal(recovered.Draft, d.Draft) {
		t.Fatal("unsupported save changed disk or lost draft")
	}
}
