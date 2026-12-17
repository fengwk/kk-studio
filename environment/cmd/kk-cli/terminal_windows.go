package main

import (
	"errors"
	"os"

	"golang.org/x/sys/windows"
)

func noEcho(input *os.File) (func() error, error) {
	handle := windows.Handle(input.Fd())
	var old uint32
	err := windows.GetConsoleMode(handle, &old)
	if errors.Is(err, windows.ERROR_INVALID_HANDLE) || errors.Is(err, windows.ERROR_INVALID_FUNCTION) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	mode := (old | windows.ENABLE_LINE_INPUT | windows.ENABLE_PROCESSED_INPUT) &^ windows.ENABLE_ECHO_INPUT
	if err := windows.SetConsoleMode(handle, mode); err != nil {
		return nil, err
	}
	return func() error { return windows.SetConsoleMode(handle, old) }, nil
}
