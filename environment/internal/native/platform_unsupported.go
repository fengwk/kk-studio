//go:build !linux && !darwin && !windows

package native

import (
	"errors"
	"os"
)

func ensurePrivateDirectory(string) error {
	return errors.New("private directories are unsupported on this platform")
}
func verifyPrivateDirectory(string) error {
	return errors.New("private directories are unsupported on this platform")
}
func verifyPrivateFile(string) error {
	return errors.New("private files are unsupported on this platform")
}
func createPrivateFile(string) error {
	return errors.New("private files are unsupported on this platform")
}
func writePrivateFile(string, []byte) error {
	return errors.New("private files are unsupported on this platform")
}
func secureNewPrivateDirectory(string) error {
	return errors.New("private directories are unsupported on this platform")
}

func openPlatformLockHandle(string) (directoryLockHandle, error) {
	return nil, errors.New("directory locks are unsupported on this platform")
}

func isOwnLeftover(os.FileInfo) bool { return false }
func processScopeInUse(string) (bool, error) {
	return false, errors.New("process scopes are unsupported on this platform")
}

// OwnProcessExists reports whether pid names a running process of the current user.
func OwnProcessExists(int) (bool, error) {
	return false, errors.New("process inspection is unsupported on this platform")
}
