package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

type promptWrites chan string

func (p promptWrites) Write(b []byte) (int, error) {
	p <- string(b)
	return len(b), nil
}

// A real terminal must disable echo before prompting and restore the original mode afterwards.
func TestReadBindingCodeDoesNotEchoOnTerminal(t *testing.T) {
	master, err := unix.Open("/dev/ptmx", unix.O_RDWR|unix.O_NOCTTY|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if errors.Is(err, unix.ENOENT) || errors.Is(err, unix.ENODEV) {
		t.Skip("no Linux pseudoterminal device")
	}
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(master)
	if err := unix.IoctlSetPointerInt(master, unix.TIOCSPTLCK, 0); err != nil {
		t.Fatal(err)
	}
	id, err := unix.IoctlGetInt(master, unix.TIOCGPTN)
	if err != nil {
		t.Fatal(err)
	}
	input, err := os.OpenFile(fmt.Sprintf("/dev/pts/%d", id), os.O_RDWR|unix.O_NOCTTY, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer input.Close()
	fd := int(input.Fd())
	before, err := unix.IoctlGetTermios(fd, terminalGet)
	if err != nil {
		t.Fatal(err)
	}
	before.Lflag |= unix.ECHO | unix.ECHONL
	if err := unix.IoctlSetTermios(fd, terminalSet, before); err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	prompt := make(promptWrites, 2)
	result := make(chan error, 1)
	const code = "pty-test-code"
	go func() {
		value, err := readBindingCode(ctx, input, prompt)
		if err == nil && value != code {
			err = errors.New("did not read the expected code")
		}
		result <- err
	}()
	select {
	case <-prompt:
	case err := <-result:
		t.Fatalf("no binding prompt: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if _, err := unix.Write(master, []byte(code+"\n")); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-result:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if _, err := unix.Read(master, make([]byte, 128)); !errors.Is(err, unix.EAGAIN) {
		t.Fatal("binding input was echoed to the terminal")
	}
	after, err := unix.IoctlGetTermios(fd, terminalGet)
	if err != nil || *after != *before {
		t.Fatal("original terminal mode was not restored")
	}
}
