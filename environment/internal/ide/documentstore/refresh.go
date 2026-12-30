package documentstore

import (
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"os"
)

// Observation pairs the authoritative document with a check of its canonical
// filename. DiskError does not invalidate the retained document.
type Observation struct {
	Document
	Disk      []byte
	Digest    Digest
	DiskError error
	Conflict  bool
}

type diskStamp struct {
	id      fileID
	digest  Digest
	problem uint8
}

// Refresh adopts a readable external version only for a clean document with
// an unambiguous identity. Otherwise it preserves the draft and advances the
// CAS token when the observed conflict changes.
func (s *Store) Refresh(path string) (Observation, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.uncertain {
		return Observation{}, ErrUncertain
	}
	d, ok := s.docs[path]
	if !ok {
		return Observation{}, os.ErrNotExist
	}
	disk, err := s.disk(path)
	o := Observation{DiskError: err}
	var stamp diskStamp
	if err == nil {
		o.Disk, o.Digest = disk.data, sha256.Sum256(disk.data)
		if disk.id != d.Identity || !bytes.Equal(disk.data, d.Base) {
			if d.Dirty || s.claimed(path, disk.id) {
				stamp = diskStamp{id: disk.id, digest: o.Digest}
			} else {
				d.Identity, d.Base, d.Draft = disk.id, disk.data, disk.data
				d.observed = diskStamp{}
				o.Document, err = s.commit(context.Background(), d, false)
				return o, err
			}
		}
	} else {
		stamp.problem = diskProblem(err)
	}
	o.Conflict = stamp != (diskStamp{})
	if stamp != d.observed {
		d.observed = stamp
		o.Document, err = s.commit(context.Background(), d, false)
		return o, err
	}
	o.Document = clone(d.Document)
	return o, nil
}

func (s *Store) claimed(path string, id fileID) bool {
	for p, d := range s.docs {
		if p != path && d.Identity == id {
			return true
		}
	}
	return false
}

func diskProblem(err error) uint8 {
	switch {
	case errors.Is(err, os.ErrNotExist):
		return 1
	case errors.Is(err, ErrNotRegular):
		return 2
	case errors.Is(err, ErrInvalidText):
		return 3
	case errors.Is(err, ErrLimit):
		return 4
	case errors.Is(err, ErrDiskChanged):
		return 5
	default:
		return 6
	}
}
