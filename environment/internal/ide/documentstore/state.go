package documentstore

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"path/filepath"
	"strings"
)

const (
	stateName    = "drafts.v1"
	stateTemp    = ".drafts-tmp-"
	minStateSize = sha256.Size + len(`{"Clock":0,"Drafts":{}}`)
)

type state struct {
	Clock  uint64
	Drafts map[string]record
}

func prepareStateDir(dir string) (string, error) {
	p, err := filepath.Abs(dir)
	if err != nil {
		return "", err
	}
	err = os.Mkdir(p, 0700)
	if err != nil && !errors.Is(err, os.ErrExist) {
		return "", err
	}
	info, err := os.Lstat(p)
	if err != nil {
		return "", err
	}
	if !info.IsDir() || !private(info) {
		return "", fmt.Errorf("state directory must be private: %w", os.ErrPermission)
	}
	p, err = filepath.EvalSymlinks(p)
	if err != nil {
		return "", err
	}
	if err = syncDir(filepath.Dir(p)); err != nil {
		return "", err
	}
	return p, nil
}

func (s *Store) load() error {
	path := filepath.Join(s.dir, stateName)
	info, err := os.Lstat(path)
	if err == nil {
		if !info.Mode().IsRegular() || !private(info) {
			return fmt.Errorf("unsafe document state: %w", os.ErrPermission)
		}
		f, err := os.OpenFile(path, os.O_RDONLY|readFlags, 0)
		if err != nil {
			return err
		}
		blob, err := readBounded(f, s.limits.MaxStateBytes)
		closeErr := f.Close()
		if err != nil || closeErr != nil {
			return errors.Join(err, closeErr)
		}
		if len(blob) < minStateSize {
			return errors.New("truncated document state")
		}
		digest := sha256.Sum256(blob[sha256.Size:])
		if !bytes.Equal(digest[:], blob[:sha256.Size]) {
			return errors.New("document state checksum mismatch")
		}
		var saved state
		if err := json.Unmarshal(blob[sha256.Size:], &saved); err != nil {
			return fmt.Errorf("invalid document state: %w", err)
		}
		for path, d := range saved.Drafts {
			if path != d.Path || !validPath(path) || s.privateName(path) || !d.Dirty || d.Revision == 0 || d.Revision > saved.Clock || !validText(d.Base) || !validText(d.Draft) {
				return errors.New("invalid document record")
			}
			if int64(len(d.Base)) > s.limits.MaxTextBytes || int64(len(d.Draft)) > s.limits.MaxTextBytes {
				return ErrLimit
			}
			s.docs[path] = d
		}
		s.clock = saved.Clock
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return err
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), stateTemp) && e.Type().IsRegular() {
			if err := os.Remove(filepath.Join(s.dir, e.Name())); err != nil {
				return err
			}
		}
	}
	return nil
}

func (s *Store) commit(ctx context.Context, d record, drop bool) (Document, error) {
	if err := ctx.Err(); err != nil {
		return Document{}, err
	}
	if s.clock == math.MaxUint64 {
		return Document{}, ErrLimit
	}
	d.Revision = s.clock + 1
	saved := state{Clock: d.Revision, Drafts: make(map[string]record)}
	for path, doc := range s.docs {
		if doc.Dirty {
			saved.Drafts[path] = doc
		}
	}
	if drop || !d.Dirty {
		delete(saved.Drafts, d.Path)
	} else {
		saved.Drafts[d.Path] = d
	}
	payload, err := json.Marshal(saved)
	if err != nil {
		return Document{}, err
	}
	if int64(len(payload)) > s.limits.MaxStateBytes-sha256.Size {
		return Document{}, ErrLimit
	}
	if err := s.publish(ctx, payload); err != nil {
		return Document{}, err
	}
	s.clock = saved.Clock
	if drop {
		delete(s.docs, d.Path)
		return Document{}, nil
	}
	s.docs[d.Path] = d
	return clone(d.Document), nil
}

func (s *Store) publish(ctx context.Context, payload []byte) error {
	f, err := os.CreateTemp(s.dir, stateTemp)
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	digest := sha256.Sum256(payload)
	if _, err = f.Write(digest[:]); err == nil {
		_, err = f.Write(payload)
	}
	if err == nil {
		err = f.Sync()
	}
	if err = errors.Join(err, f.Close()); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if err = publishState(f.Name(), filepath.Join(s.dir, stateName)); err != nil {
		return err
	}
	if err = syncDir(s.dir); err != nil {
		// The new state is visible but may not survive power loss. No further
		// operations may overwrite either possible generation using stale memory.
		s.uncertain = true
		return errors.Join(ErrUncertain, err)
	}
	return nil
}

func readBounded(f *os.File, limit int64) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, ErrLimit
	}
	return data, nil
}
