package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"runtime"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
)

type remoteExitError struct {
	code uint32
}

func (e *remoteExitError) Error() string {
	return fmt.Sprintf("remote command exited with status %d", e.code)
}

func streamEnvExec(ctx context.Context, request executionipc.ExecRequest, stdout, stderr io.Writer) error {
	result, err := executionipc.CallExec(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv), request, stdout, stderr)
	if result.OperationID != "" && !id.Valid(result.OperationID) {
		return errors.New("invalid remote operation ID; command outcome is unknown")
	}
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
