package card

import (
	"errors"
	"fmt"
	"path/filepath"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// LockInstall verifies the existing private card store and target card directory,
// then acquires the store's outer install lock. It never creates or changes
// permissions of an unverified directory.
func (s Store) LockInstall(id string) (native.DirectoryLock, string, error) {
	id = strings.ToLower(id)
	if !uuid.Canonical(id) {
		return nil, "", errors.New("environmentId must be a UUID")
	}
	root, err := s.root(false)
	if err != nil {
		return nil, "", err
	}
	dir := filepath.Join(root, id)
	if err := verifyCardDirectory(dir); err != nil {
		return nil, "", err
	}
	lock, err := native.AcquireDirectoryLock(root, native.InstallLockFileName)
	if errors.Is(err, native.ErrDirectoryLockBusy) {
		return nil, "", errors.New("another local environment operation is in progress")
	}
	if err != nil {
		return nil, "", fmt.Errorf("lock local card storage: %w", err)
	}
	if err := verifyCardDirectory(dir); err != nil {
		return nil, "", errors.Join(err, lock.Close())
	}
	return lock, dir, nil
}
