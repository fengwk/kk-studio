//go:build linux || darwin

package main

import (
	"os"

	"golang.org/x/sys/unix"
)

func openIDEViewsNoFollow(dataDir string) *os.File {
	parent := unix.AT_FDCWD
	const flags = unix.O_RDONLY | unix.O_DIRECTORY | unix.O_NOFOLLOW | unix.O_CLOEXEC
	for _, name := range []string{dataDir, "ide", "views"} {
		fd, err := unix.Openat(parent, name, flags, 0)
		if parent != unix.AT_FDCWD {
			_ = unix.Close(parent)
		}
		if err != nil {
			return nil
		}
		var stat unix.Stat_t
		if err := unix.Fstat(fd, &stat); err != nil || stat.Uid != uint32(os.Getuid()) || stat.Mode&0777 != 0700 {
			_ = unix.Close(fd)
			return nil
		}
		parent = fd
	}
	return os.NewFile(uintptr(parent), "ide/views")
}

func isPlainIDEFile(os.FileInfo) bool { return true }
