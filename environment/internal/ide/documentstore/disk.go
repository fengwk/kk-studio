package documentstore

import (
	"crypto/rand"
	"encoding/hex"
	"os"
	"path/filepath"
)

// File identity is independent of the content comparison. Birth time, where
// available, mitigates file ID reuse after unlink and recreation.
type fileID struct {
	Volume, Number           uint64
	BirthSeconds, BirthNanos int64
}

func stageName() (string, error) {
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return "", err
	}
	return ".kk-document-" + hex.EncodeToString(nonce[:]), nil
}

type diskFile struct {
	id   fileID
	info os.FileInfo
	data []byte
}

func (s *Store) disk(path string) (diskFile, error) {
	if !validPath(path) || s.privatePath(path) {
		return diskFile{}, os.ErrInvalid
	}
	return s.readFile(func() (os.FileInfo, error) {
		// Recheck on the final stat too, so an exchanged parent symlink does
		// not turn a previously canonical subscription into an alias read.
		resolved, err := filepath.EvalSymlinks(path)
		if err != nil {
			return nil, err
		}
		if s.privatePath(resolved) {
			return nil, os.ErrInvalid
		}
		if resolved != path {
			return nil, ErrDiskChanged
		}
		return os.Lstat(path)
	}, func() (*os.File, error) {
		return os.OpenFile(path, os.O_RDONLY|readFlags, 0)
	})
}

func (s *Store) readFile(lstat func() (os.FileInfo, error), open func() (*os.File, error)) (diskFile, error) {
	named, err := lstat()
	if err != nil {
		return diskFile{}, err
	}
	if !named.Mode().IsRegular() {
		return diskFile{}, ErrNotRegular
	}
	f, err := open()
	if err != nil {
		return diskFile{}, err
	}
	defer f.Close()
	before, err := f.Stat()
	if err != nil {
		return diskFile{}, err
	}
	if !before.Mode().IsRegular() {
		return diskFile{}, ErrNotRegular
	}
	if !os.SameFile(named, before) {
		return diskFile{}, ErrDiskChanged
	}
	id, err := identify(f, before)
	if err != nil {
		return diskFile{}, err
	}
	data, err := readBounded(f, s.limits.MaxTextBytes)
	if err != nil {
		return diskFile{}, err
	}
	after, err := f.Stat()
	if err != nil {
		return diskFile{}, err
	}
	named, err = lstat()
	if err != nil {
		return diskFile{}, err
	}
	if !named.Mode().IsRegular() || !os.SameFile(after, named) || before.Size() != int64(len(data)) || before.Size() != after.Size() || before.ModTime() != after.ModTime() {
		return diskFile{}, ErrDiskChanged
	}
	if !validText(data) {
		return diskFile{}, ErrInvalidText
	}
	return diskFile{id, after, data}, nil
}
