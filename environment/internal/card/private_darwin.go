//go:build !ios

package card

import (
	"fmt"
	"syscall"
	"unsafe"

	"golang.org/x/sys/unix"
)

// Darwin ACLs can grant access independently of the POSIX mode. Require no ACL.
func verifyNoExtendedACL(path string) error {
	name, err := unix.BytePtrFromString(path)
	if err != nil {
		return err
	}
	attrs := unix.Attrlist{Bitmapcount: unix.ATTR_BIT_MAP_COUNT, Commonattr: unix.ATTR_CMN_EXTENDED_SECURITY}
	// getattrlist(2) returns the full size, followed here by a single attrreference
	// (relative offset and length). An absent ACL has no variable-length data.
	var out [3]uint32
	size := unsafe.Sizeof(out)
	_, _, errno := syscall.Syscall6(syscall.SYS_GETATTRLIST, uintptr(unsafe.Pointer(name)), uintptr(unsafe.Pointer(&attrs)),
		uintptr(unsafe.Pointer(&out)), size, unix.FSOPT_NOFOLLOW|unix.FSOPT_REPORT_FULLSIZE, 0)
	if errno != 0 {
		return fmt.Errorf("check owner-only permissions for %s: %w", path, errno)
	}
	if out[0] != uint32(size) || out[2] != 0 {
		return fmt.Errorf("expected no extended ACL: %s", path)
	}
	return nil
}

func publishDirectory(from, to string) error {
	return unix.RenamexNp(from, to, unix.RENAME_EXCL)
}
