//go:build !android

package card

import "golang.org/x/sys/unix"

// On Linux the group permission bits are the ACL mask for all additional access grants.
func verifyNoExtendedACL(string) error { return nil }

func publishDirectory(from, to string) error {
	return unix.Renameat2(unix.AT_FDCWD, from, unix.AT_FDCWD, to, unix.RENAME_NOREPLACE)
}
