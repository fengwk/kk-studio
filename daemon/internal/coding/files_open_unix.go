//go:build unix

package coding

import (
	"os"
	"syscall"
)

// O_NONBLOCK keeps a FIFO swapped in after Lstat from blocking the open.
const mutationOpenFlags = syscall.O_NOFOLLOW | syscall.O_NONBLOCK

func mutationLstat(path string) (os.FileInfo, error) { return os.Lstat(path) }
