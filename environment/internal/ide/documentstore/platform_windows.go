package documentstore

import (
	"os"
	"syscall"

	"golang.org/x/sys/windows"
)

const readFlags = syscall.FILE_FLAG_OPEN_REPARSE_POINT

// The Daemon must provision a directory with a private inherited DACL.
func private(os.FileInfo) bool { return true }

// MoveFileEx uses write-through publication; there is no portable directory fsync on Windows.
func syncDir(string) error { return nil }

func publishState(from, to string) error {
	src, err := windows.UTF16PtrFromString(from)
	if err != nil {
		return err
	}
	dst, err := windows.UTF16PtrFromString(to)
	if err != nil {
		return err
	}
	return windows.MoveFileEx(src, dst, windows.MOVEFILE_REPLACE_EXISTING|windows.MOVEFILE_WRITE_THROUGH)
}

func identify(f *os.File, _ os.FileInfo) (fileID, error) {
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(windows.Handle(f.Fd()), &info); err != nil {
		return fileID{}, err
	}
	if info.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT != 0 {
		return fileID{}, ErrNotRegular
	}
	return fileID{Volume: uint64(info.VolumeSerialNumber), Number: uint64(info.FileIndexHigh)<<32 | uint64(info.FileIndexLow), BirthSeconds: info.CreationTime.Nanoseconds() / 1e9, BirthNanos: info.CreationTime.Nanoseconds() % 1e9}, nil
}
