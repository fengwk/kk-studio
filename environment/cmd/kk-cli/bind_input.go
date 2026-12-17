package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
)

func readBindingCode(ctx context.Context, stdin *os.File, prompt io.Writer) (code string, err error) {
	if ctx.Err() != nil {
		return "", errors.New("binding canceled")
	}
	restore, err := noEcho(stdin)
	if err != nil {
		return "", errors.New("cannot disable terminal echo; provide the binding code on stdin")
	}
	if restore != nil {
		defer func() {
			if restore() != nil {
				code = ""
				err = errors.Join(err, errors.New("cannot restore terminal echo"))
			}
			_, _ = fmt.Fprintln(prompt)
		}()
		if _, err := fmt.Fprint(prompt, "Binding code: "); err != nil {
			return "", errors.New("cannot prompt for the binding code")
		}
	}
	result := make(chan string, 1)
	go func() {
		// Bounded input; terminal cancellation restores echo before the CLI exits.
		line, err := bufio.NewReaderSize(stdin, 4098).ReadSlice('\n')
		if err != nil && err != io.EOF {
			result <- ""
			return
		}
		result <- strings.TrimSuffix(strings.TrimSuffix(string(line), "\n"), "\r")
	}()
	select {
	case <-ctx.Done():
		return "", errors.New("binding canceled")
	case code := <-result:
		if ctx.Err() != nil {
			return "", errors.New("binding canceled")
		}
		if code == "" || len(code) > 4096 {
			return "", errors.New("enter one non-empty binding code")
		}
		return code, nil
	}
}
