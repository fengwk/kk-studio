//go:build unix

package main

import "golang.org/x/sys/unix"

// Opening a FIFO must not wait for a writer, even if the path was replaced after Stat.
const toolFileOpenFlags = unix.O_NONBLOCK
