//go:build unix

package coding

import (
	"os"
	"syscall"
)

// A regular file replaced with a FIFO between stat and open must not block.
const agentReadFlags = os.O_RDONLY | syscall.O_NONBLOCK
