package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	loginEnvironmentCommand        = "__login-environment"
	loginEnvironmentMaxStdoutBytes = 4 << 20
	loginEnvironmentMaxStderrBytes = 1 << 20
)

var errLoginEnvironmentCleanup = errors.New("sample Bash login environment: process tree cleanup could not be confirmed")

func loginEnvironmentMain(args []string) int {
	if len(args) != 1 {
		return 2
	}
	marker := loginEnvironmentMarker(args[0])
	if _, err := os.Stdout.Write(marker); err != nil {
		return 1
	}
	if _, err := io.WriteString(os.Stdout, strings.Join(os.Environ(), "\x00")); err != nil {
		return 1
	}
	if _, err := os.Stdout.Write(marker); err != nil {
		return 1
	}
	return 0
}

func loginEnvironmentMarker(nonce string) []byte {
	return []byte("\x00kk-studio-login-env:" + nonce + "\x00")
}

func loadLoginEnvironment(ctx context.Context, processes native.Supervisor, bash string) ([]string, error) {
	return probeLoginEnvironment(ctx, processes, bash, 10*time.Second)
}

func probeLoginEnvironment(ctx context.Context, processes native.Supervisor, bash string, timeout time.Duration) ([]string, error) {
	return probeLoginEnvironmentWithLimits(ctx, processes, bash, timeout, loginEnvironmentMaxStdoutBytes, loginEnvironmentMaxStderrBytes)
}

func probeLoginEnvironmentWithLimits(ctx context.Context, processes native.Supervisor, bash string, timeout time.Duration, maxStdout, maxStderr int64) (_ []string, resultErr error) {
	executable, err := os.Executable()
	if err != nil {
		return nil, errors.New("sample Bash login environment: daemon executable is unavailable")
	}
	nonce := uuid.New()
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	// Git Bash translates PATH when exec'ing a native program. Pass the executable
	// as an argument, not interpolated shell text (the path may contain spaces).
	process, err := processes.Start(ctx, native.ProcessSpec{Executable: bash, Args: []string{"-lc", `exec "$1" "$2" "$3"`, "bash", filepath.ToSlash(executable), loginEnvironmentCommand, nonce}})
	if err != nil {
		return nil, errors.Join(loginEnvironmentProcessError(ctx, "could not start Bash"), loginEnvironmentScopeError(err))
	}
	var terminateOnce sync.Once
	var terminateErr error
	terminateProcess := func() error {
		terminateOnce.Do(func() {
			cleanup, stop := context.WithTimeout(context.Background(), 10*time.Second)
			defer stop()
			terminateErr = process.Terminate(cleanup, 0)
			// Defensively close pipes even if a custom Supervisor's Terminate did not,
			// so blocked reader goroutines always unblock before readers.Wait().
			_ = process.Stdout().Close()
			_ = process.Stderr().Close()
			_ = process.Stdin().Close()
		})
		return terminateErr
	}
	var readers sync.WaitGroup
	defer func() {
		if resultErr != nil {
			if err := terminateProcess(); err != nil {
				resultErr = errors.Join(resultErr, errLoginEnvironmentCleanup)
			}
		}
		readers.Wait()
	}()
	// A login profile must see EOF if it tries to read stdin.
	if err := process.Stdin().Close(); err != nil {
		return nil, loginEnvironmentProcessError(ctx, "could not close Bash stdin")
	}
	// Drain both pipes with bounded reads before Wait, which closes them. Never
	// include profile output in any error or log.
	type stdoutResult struct {
		data     []byte
		exceeded bool
		err      error
	}
	type stderrResult struct {
		exceeded bool
		err      error
	}
	stdoutCh := make(chan stdoutResult, 1)
	stderrCh := make(chan stderrResult, 1)
	readers.Add(2)
	go func() {
		defer readers.Done()
		data, exceeded, err := readBounded(process.Stdout(), maxStdout)
		stdoutCh <- stdoutResult{data: data, exceeded: exceeded, err: err}
	}()
	go func() {
		defer readers.Done()
		exceeded, err := discardBounded(process.Stderr(), maxStderr)
		stderrCh <- stderrResult{exceeded: exceeded, err: err}
	}()
	var stdoutCaptured stdoutResult
	var stderrCaptured stderrResult
	for stdoutCh != nil || stderrCh != nil {
		select {
		case stdoutCaptured = <-stdoutCh:
			stdoutCh = nil
			if stdoutCaptured.exceeded {
				return nil, errors.New("sample Bash login environment: Bash stdout exceeded size limit")
			}
		case stderrCaptured = <-stderrCh:
			stderrCh = nil
			if stderrCaptured.exceeded {
				return nil, errors.New("sample Bash login environment: Bash stderr exceeded size limit")
			}
		case <-ctx.Done():
			return nil, loginEnvironmentProcessError(ctx, "could not read Bash output")
		}
	}
	exit, err := process.Wait(ctx)
	if err != nil || ctx.Err() != nil {
		return nil, errors.Join(loginEnvironmentProcessError(ctx, "could not wait for Bash"), loginEnvironmentScopeError(err))
	}
	if exit.Code == nil {
		return nil, errors.New("sample Bash login environment: Bash did not exit normally")
	}
	if *exit.Code != 0 {
		return nil, fmt.Errorf("sample Bash login environment: Bash exited with code %d", *exit.Code)
	}
	if stdoutCaptured.err != nil || stderrCaptured.err != nil {
		return nil, errors.New("sample Bash login environment: could not read Bash output")
	}
	return parseLoginEnvironment(stdoutCaptured.data, loginEnvironmentMarker(nonce))
}

func readBounded(r io.Reader, limit int64) ([]byte, bool, error) {
	data, err := io.ReadAll(io.LimitReader(r, limit+1))
	if err != nil {
		return nil, false, err
	}
	if int64(len(data)) > limit {
		return nil, true, nil
	}
	return data, false, nil
}

func discardBounded(r io.Reader, limit int64) (bool, error) {
	n, err := io.Copy(io.Discard, io.LimitReader(r, limit+1))
	if err != nil {
		return false, err
	}
	return n > limit, nil
}

func loginEnvironmentProcessError(ctx context.Context, message string) error {
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return errors.New("sample Bash login environment: timed out")
	}
	if ctx.Err() != nil {
		return fmt.Errorf("sample Bash login environment: %w", ctx.Err())
	}
	return errors.New("sample Bash login environment: " + message)
}

func loginEnvironmentScopeError(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, native.ErrScopeNotConverged) {
		return errLoginEnvironmentCleanup
	}
	return nil
}

func parseLoginEnvironment(data, marker []byte) ([]string, error) {
	_, payload, found := bytes.Cut(data, marker)
	if !found {
		return nil, errors.New("sample Bash login environment: missing output marker")
	}
	payload, _, found = bytes.Cut(payload, marker)
	if !found {
		return nil, errors.New("sample Bash login environment: missing output marker")
	}
	environment := []string{}
	if len(payload) > 0 {
		environment = strings.Split(string(payload), "\x00")
	}
	environment = slices.DeleteFunc(environment, func(entry string) bool {
		key, _, _ := strings.Cut(entry, "=")
		if runtime.GOOS == "windows" {
			key = strings.ToUpper(key)
		}
		switch key {
		case "PWD", "OLDPWD", "SHLVL", "_", native.ProcessScopeEnvVar:
			return true
		}
		return false
	})
	slices.Sort(environment)
	return environment, nil
}
