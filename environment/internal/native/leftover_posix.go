//go:build linux || darwin

package native

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"strconv"
	"strings"
	"syscall"
)

func isOwnLeftover(info os.FileInfo) bool { return ownedByCurrentUser(info) }

// processScopeInUse reports whether the scope's session still has a live member. A helper that
// never published its session cannot obtain a permit from a dead Daemon and exits by itself.
func processScopeInUse(dir string) (bool, error) {
	value, err := readState(dir, scopeFile)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	sid, err := strconv.Atoi(strings.TrimSpace(string(value)))
	if err != nil || sid <= 0 {
		return false, fmt.Errorf("invalid process scope in %s", dir)
	}
	members, err := sessionMembers(sid)
	if err != nil {
		return false, err
	}
	for _, member := range members {
		if member.isLive() {
			return true, nil
		}
	}
	return false, nil
}

// OwnProcessExists reports whether pid names an existing process of the current user.
func OwnProcessExists(pid int) (bool, error) {
	err := syscall.Kill(pid, 0)
	if errors.Is(err, syscall.ESRCH) || errors.Is(err, syscall.EPERM) {
		return false, nil
	}
	return err == nil, err
}
