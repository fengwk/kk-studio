//go:build linux || darwin

package main

import (
	"errors"
	"os"

	"golang.org/x/sys/unix"
)

func noEcho(input *os.File) (func() error, error) {
	fd := int(input.Fd())
	old, err := unix.IoctlGetTermios(fd, terminalGet)
	if errors.Is(err, unix.ENOTTY) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	mode := *old
	mode.Lflag &^= unix.ECHO | unix.ECHONL
	mode.Lflag |= unix.ICANON | unix.ISIG
	mode.Iflag &^= unix.IGNCR | unix.INLCR
	mode.Iflag |= unix.ICRNL
	if err := unix.IoctlSetTermios(fd, terminalSet, &mode); err != nil {
		return nil, err
	}
	return func() error { return unix.IoctlSetTermios(fd, terminalSet, old) }, nil
}
