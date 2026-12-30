//go:build unix

package coding

import (
	"os"
	"syscall"
)

// O_NONBLOCK keeps a FIFO swapped in after Lstat from blocking the open.
const mutationOpenFlags = syscall.O_NOFOLLOW | syscall.O_NONBLOCK

func mutationLstat(path string) (os.FileInfo, error) { return os.Lstat(path) }

// Pass O_NONBLOCK at open time; enabling it afterward is too late for a FIFO.
const readOpenFlags = syscall.O_NONBLOCK | syscall.O_NOCTTY
const readDirOpenFlags = readOpenFlags

func statReadPath(path string) (os.FileInfo, error) { return os.Stat(path) }
