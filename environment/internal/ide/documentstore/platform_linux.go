package documentstore

import (
	"errors"
	"os"
	"syscall"

	"golang.org/x/sys/unix"
)

func identify(f *os.File, info os.FileInfo) (fileID, error) {
	st := info.Sys().(*syscall.Stat_t)
	id := fileID{Volume: uint64(st.Dev), Number: st.Ino}
	var birth unix.Statx_t
	err := unix.Statx(int(f.Fd()), "", unix.AT_EMPTY_PATH, unix.STATX_BTIME, &birth)
	if err == nil && birth.Mask&unix.STATX_BTIME != 0 {
		id.BirthSeconds, id.BirthNanos = birth.Btime.Sec, int64(birth.Btime.Nsec)
	}
	return id, nil
}

func plainMetadata(f *os.File, _ os.FileInfo) error {
	n, err := unix.Flistxattr(int(f.Fd()), nil)
	if err != nil || n != 0 {
		return errors.Join(ErrUnsafeSave, err)
	}
	return nil
}
