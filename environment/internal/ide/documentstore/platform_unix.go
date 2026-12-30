//go:build linux || darwin

package documentstore

import (
	"errors"
	"os"
	"syscall"
)

// A racing replacement by a FIFO must not block a Daemon worker.
const readFlags = syscall.O_NOFOLLOW | syscall.O_NONBLOCK

func private(info os.FileInfo) bool {
	return info.Mode().Perm()&0077 == 0 && info.Sys().(*syscall.Stat_t).Uid == uint32(os.Geteuid())
}

func syncDir(path string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	return errors.Join(f.Sync(), f.Close())
}

func publishState(from, to string) error { return os.Rename(from, to) }
