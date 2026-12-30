package documentstore

import (
	"errors"
	"os"
	"syscall"
	"unsafe"

	"golang.org/x/sys/unix"
)

func identify(_ *os.File, info os.FileInfo) (fileID, error) {
	st := info.Sys().(*syscall.Stat_t)
	return fileID{uint64(st.Dev), st.Ino, st.Birthtimespec.Sec, st.Birthtimespec.Nsec}, nil
}

func plainMetadata(f *os.File, info os.FileInfo) error {
	if info.Sys().(*syscall.Stat_t).Flags != 0 {
		return ErrUnsafeSave
	}
	n, err := unix.Flistxattr(int(f.Fd()), nil)
	if err != nil || n != 0 {
		return errors.Join(ErrUnsafeSave, err)
	}
	// Darwin ACLs are separate from listed xattrs. With RETURNED_ATTRS,
	// fgetattrlist sets EXTENDED_SECURITY only when it returns an ACL.
	// The buffer starts with its length and the five returned attribute masks.
	const extended = unix.ATTR_CMN_EXTENDED_SECURITY
	attrs := unix.Attrlist{Bitmapcount: unix.ATTR_BIT_MAP_COUNT, Commonattr: unix.ATTR_CMN_RETURNED_ATTRS | extended}
	var result [8]uint32
	_, _, errno := syscall.Syscall6(unix.SYS_FGETATTRLIST, f.Fd(), uintptr(unsafe.Pointer(&attrs)), uintptr(unsafe.Pointer(&result)), unsafe.Sizeof(result), 0, 0)
	if errno != 0 {
		return errors.Join(ErrUnsafeSave, errno)
	}
	if result[0] < 24 || result[1]&unix.ATTR_CMN_RETURNED_ATTRS == 0 || result[1]&extended != 0 {
		return ErrUnsafeSave
	}
	return nil
}
