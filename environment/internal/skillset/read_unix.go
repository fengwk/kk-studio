//go:build unix

package skillset

import (
	"os"
	"syscall"
)

// A regular file replaced with a FIFO between stat and open must not block.
const readFlags = os.O_RDONLY | syscall.O_NONBLOCK
