package workspace

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
)

const ownershipVersion = 1

type sessionOwnership struct {
	Version   int    `json:"version"`
	SessionID string `json:"sessionId"`
}

type repoOwnership struct {
	Version   int    `json:"version"`
	SessionID string `json:"sessionId"`
}

type threadOwnership struct {
	Version       int    `json:"version"`
	SessionID     string `json:"sessionId"`
	ThreadID      string `json:"threadId"`
	InitialCommit string `json:"initialCommit"`
}

func readRegularFile(path string, maxBytes int64) ([]byte, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() > maxBytes {
		return nil, fmt.Errorf("%w: metadata file is not a bounded regular file: %s", ErrUnsafeContent, path)
	}
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer func() { _ = file.Close() }()
	data, err := io.ReadAll(io.LimitReader(file, maxBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxBytes {
		return nil, fmt.Errorf("%w: metadata file exceeds limit", ErrUnsafeContent)
	}
	return data, nil
}

func writeNewJSON(path string, value any) error {
	parentInfo, err := os.Lstat(filepath.Dir(path))
	if err != nil || parentInfo.Mode()&os.ModeSymlink != 0 || !parentInfo.IsDir() {
		return fmt.Errorf("%w: control marker parent is unsafe", ErrUnsafeContent)
	}
	data, err := json.Marshal(value)
	if err != nil {
		return err
	}
	data = append(data, '\n')
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	if _, err := file.Write(data); err != nil {
		_ = file.Close()
		_ = os.Remove(path)
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	return nil
}

func readJSON(path string, target any) error {
	data, err := readRegularFile(path, 4096)
	if err != nil {
		return err
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return fmt.Errorf("%w: invalid ownership marker", ErrUnsafeContent)
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return fmt.Errorf("%w: trailing ownership marker data", ErrUnsafeContent)
	}
	return nil
}

func (m *Manager) sessionOwnerPath(sessionID string) string {
	return filepath.Join(m.sessionDir(sessionID), ".kk-studio-workspace.json")
}

func (m *Manager) repoOwnerPath(sessionID string) string {
	return filepath.Join(m.repoDir(sessionID), "kk-studio-workspace.owner.json")
}

func (m *Manager) threadOwnerPath(sessionID, threadID string) string {
	return filepath.Join(m.sessionDir(sessionID), "threads", threadID+".managed.json")
}

func (m *Manager) requireSessionOwner(sessionID string) error {
	var owner sessionOwnership
	if err := readJSON(m.sessionOwnerPath(sessionID), &owner); err != nil {
		return err
	}
	if owner.Version != ownershipVersion || owner.SessionID != sessionID {
		return fmt.Errorf("%w: Session ownership marker mismatch", ErrUnsafeContent)
	}
	return nil
}

func (m *Manager) ensureSessionOwner(sessionID string) error {
	if err := m.requireSessionOwner(sessionID); err == nil {
		return nil
	}
	return writeNewJSON(m.sessionOwnerPath(sessionID), sessionOwnership{Version: ownershipVersion, SessionID: sessionID})
}

func (m *Manager) requireRepoOwner(sessionID string) error {
	var owner repoOwnership
	if err := readJSON(m.repoOwnerPath(sessionID), &owner); err != nil {
		return err
	}
	if owner.Version != ownershipVersion || owner.SessionID != sessionID {
		return fmt.Errorf("%w: repository ownership marker mismatch", ErrUnsafeContent)
	}
	return nil
}

func (m *Manager) writeRepoOwner(sessionID string) error {
	return writeNewJSON(m.repoOwnerPath(sessionID), repoOwnership{Version: ownershipVersion, SessionID: sessionID})
}

func (m *Manager) readThreadOwner(sessionID, threadID string) (threadOwnership, error) {
	var owner threadOwnership
	if err := readJSON(m.threadOwnerPath(sessionID, threadID), &owner); err != nil {
		return threadOwnership{}, err
	}
	if owner.Version != ownershipVersion || owner.SessionID != sessionID || owner.ThreadID != threadID || !isHexObjectID(owner.InitialCommit) {
		return threadOwnership{}, fmt.Errorf("%w: Thread ownership marker mismatch", ErrUnsafeContent)
	}
	return owner, nil
}
