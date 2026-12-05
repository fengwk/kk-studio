package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"slices"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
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
	if err != nil {
		if result.OperationID != "" {
			return fmt.Errorf("%w (operationId %s)", err, result.OperationID)
		}
		return err
	}
	if result.ExitCode == nil {
		return errors.New("remote command outcome is unknown")
	}
	if *result.ExitCode != 0 {
		return &remoteExitError{code: *result.ExitCode}
	}
	return nil
}
