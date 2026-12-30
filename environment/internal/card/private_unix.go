//go:build (linux && !android) || (darwin && !ios)

package card

import (
	"fmt"
	"os"
	"syscall"
)

func makePrivateDirectory(path string) error { return os.Mkdir(path, 0700) }

func openCardFileForRead(path string) (*os.File, error) { return os.Open(path) }

func verifyPrivate(path string, directory bool) error {
	st, err := os.Lstat(path)
	if err != nil {
		return err
	}
	stat := st.Sys().(*syscall.Stat_t)
	if stat.Uid != uint32(os.Geteuid()) {
		return fmt.Errorf("not owned by the current user: %s", path)
	}
	if directory && st.Mode() != os.ModeDir|0700 {
		return fmt.Errorf("expected a real directory with mode 0700: %s", path)
	}
	if !directory && (st.Mode() != 0600 || stat.Nlink != 1) {
		return fmt.Errorf("expected a regular file with mode 0600 and no additional hard links: %s", path)
	}
	return verifyNoExtendedACL(path)
}
