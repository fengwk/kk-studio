package main

import (
	"context"
	"encoding/json"
	"io"
	"slices"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func (f *executionForwarder) exec(ctx context.Context, identity executionipc.Identity, request executionipc.ExecRequest, stdout, stderr io.Writer) (executionipc.ExecResult, error) {
	f.mu.RLock()
	handler := f.execHandler
	f.mu.RUnlock()
	if handler == nil {
		return executionipc.ExecResult{}, executionipc.ErrUnavailable
	}
	return handler(ctx, identity, request, stdout, stderr)
}

func parseCopy(args []string) (copyRequest, bool) {
	a, ok := parseOperands(localSyntax[string(executionipc.EnvCopy)], args)
	if !ok || !slices.Equal(args, a.canonical()) || !validLocalOperands(executionipc.EnvCopy, a) {
		return copyRequest{}, false
	}
	return copyRequest{a.options["from"], a.options["to"], a.options["src"], a.options["dst"]}, true
}

func withDaemonCopy(next executionipc.Handler, core daemonCopyRuntime, local int64) executionipc.Handler {
	return func(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if request.Operation != executionipc.EnvCopy {
			return next(ctx, identity, request)
		}
		copy, valid := parseCopy(request.Args)
		if !valid {
			return nil, executionipc.ErrInvalidArguments
		}
		return runDaemonCopy(ctx, core, identity, local, copy)
	}
}
