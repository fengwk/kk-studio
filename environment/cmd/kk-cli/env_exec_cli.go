package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"runtime"
	"slices"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

type remoteExitError struct {
	code uint32
}

func (e *remoteExitError) Error() string {
	return fmt.Sprintf("remote command exited with status %d", e.code)
}

func runEnvExec(ctx context.Context, args []string, stdout, stderr io.Writer) error {
	separator := slices.Index(args, "--")
	if separator < 0 || separator+1 >= len(args) || args[separator+1] == "" {
		return errors.New("usage: kk-cli env exec --env <env> --workdir <dir> -- <cmd...>")
	}
	flags := quietFlags()
	target := flags.String("env", "", "")
	workdir := flags.String("workdir", "", "")
	if err := flags.Parse(args[:separator]); err != nil || flags.NArg() != 0 || *target == "" || *workdir == "" {
		return errors.New("usage: kk-cli env exec --env <env> --workdir <dir> -- <cmd...>")
	}
	result, err := executionipc.CallExec(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.ExecRequest{Target: *target, Workdir: *workdir, Argv: args[separator+1:]}, stdout, stderr)
	if err == nil {
		switch result.Status {
		case executionipc.ExecExited, executionipc.ExecTerminated:
			switch {
			case result.ExitCode != nil && *result.ExitCode == 0:
				return nil
			case result.ExitCode != nil && *result.ExitCode > 255 && runtime.GOOS != "windows":
				// A POSIX exit status keeps only the low 8 bits, which would turn 256 into success.
				err = fmt.Errorf("remote command exited with status %d", *result.ExitCode)
			case result.ExitCode != nil:
				return &remoteExitError{code: *result.ExitCode}
			case result.Status == executionipc.ExecTerminated:
				err = errors.New("remote command was terminated without an exit code")
			default:
				err = errors.New("remote command exited without an exit code")
			}
		case executionipc.ExecNotStarted:
			err = errors.New("remote command was not started")
		case executionipc.ExecUnknown:
			err = errors.New("remote command outcome is unknown")
		}
	}
	if err != nil && result.OperationID != "" {
		return fmt.Errorf("%w (operationId %s)", err, result.OperationID)
	}
	return err
}
