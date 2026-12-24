//go:build windows

package native

import (
	"errors"
	"os"

	"golang.org/x/sys/windows"
)

// The Windows temporary directory belongs to the current user.
func isOwnLeftover(os.FileInfo) bool { return true }

// processScopeInUse reports whether the scope's named Job still exists. The helper owns the
// only lasting handle, so the Job disappears with it.
func processScopeInUse(dir string) (bool, error) {
	job, err := openWindowsJob(jobNameFor(dir))
	if errors.Is(err, windows.ERROR_FILE_NOT_FOUND) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return true, windows.CloseHandle(job)
}

// OwnProcessExists reports whether pid names a running process of the current user.
func OwnProcessExists(pid int) (bool, error) {
	return ownProcessExists(pid, windows.OpenProcess)
}

func ownProcessExists(pid int, open func(uint32, bool, uint32) (windows.Handle, error)) (bool, error) {
	process, err := open(windows.SYNCHRONIZE, false, uint32(pid))
	if errors.Is(err, windows.ERROR_INVALID_PARAMETER) || errors.Is(err, windows.ERROR_ACCESS_DENIED) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	status, err := windows.WaitForSingleObject(process, 0)
	return status == uint32(windows.WAIT_TIMEOUT), errors.Join(err, windows.CloseHandle(process))
}
