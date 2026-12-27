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

type ownershipMarker struct {
	Version       int    `json:"version"`
	Scope         string `json:"scope"`
	SessionID     string `json:"sessionId"`
	ThreadID      string `json:"threadId,omitempty"`
	InitialCommit string `json:"initialCommit,omitempty"`
}

func sessionOwnerMarker(sessionID string) ownershipMarker {
	return ownershipMarker{Version: ownershipVersion, Scope: "session", SessionID: sessionID}
}

func repoOwnerMarker(sessionID string) ownershipMarker {
	return ownershipMarker{Version: ownershipVersion, Scope: "repository", SessionID: sessionID}
}

func threadOwnerMarker(sessionID, threadID, initialCommit string) ownershipMarker {
	return ownershipMarker{
		Version: ownershipVersion, Scope: "thread", SessionID: sessionID,
		ThreadID: threadID, InitialCommit: initialCommit,
	}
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
	return file.Close()
}

func requireOwnership(path string, want ownershipMarker) (ownershipMarker, error) {
	data, err := readRegularFile(path, 4096)
	if err != nil {
		return ownershipMarker{}, err
	}
	var got ownershipMarker
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&got); err != nil || decoder.Decode(&struct{}{}) != io.EOF {
		return ownershipMarker{}, fmt.Errorf("%w: invalid ownership marker", ErrUnsafeContent)
	}
	if got.Version != want.Version || got.Scope != want.Scope || got.SessionID != want.SessionID || got.ThreadID != want.ThreadID {
		return ownershipMarker{}, fmt.Errorf("%w: ownership marker mismatch at %s", ErrUnsafeContent, path)
	}
	if want.ThreadID == "" {
		if got.InitialCommit != "" {
			return ownershipMarker{}, fmt.Errorf("%w: unexpected thread commit in marker", ErrUnsafeContent)
		}
	} else if !isHexObjectID(got.InitialCommit) || want.InitialCommit != "" && got.InitialCommit != want.InitialCommit {
		return ownershipMarker{}, fmt.Errorf("%w: invalid thread ownership commit", ErrUnsafeContent)
	}
	return got, nil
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
	_, err := requireOwnership(m.sessionOwnerPath(sessionID), sessionOwnerMarker(sessionID))
	return err
}

func (m *Manager) ensureSessionOwner(sessionID string) error {
	path := m.sessionOwnerPath(sessionID)
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return writeNewJSON(path, sessionOwnerMarker(sessionID))
	} else if err != nil {
		return err
	}
	return m.requireSessionOwner(sessionID)
}

func (m *Manager) requireRepoOwner(sessionID string) error {
	_, err := requireOwnership(m.repoOwnerPath(sessionID), repoOwnerMarker(sessionID))
	return err
}

func (m *Manager) writeRepoOwner(sessionID string) error {
	return writeNewJSON(m.repoOwnerPath(sessionID), repoOwnerMarker(sessionID))
}

func (m *Manager) readThreadOwner(sessionID, threadID string) (ownershipMarker, error) {
	return requireOwnership(m.threadOwnerPath(sessionID, threadID), threadOwnerMarker(sessionID, threadID, ""))
}
