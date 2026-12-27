package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

type copyRequest struct{ from, to, src, dst string }

type copyResult struct {
	OperationID string `json:"operationId"`
	Status      string `json:"status"`
}

type daemonCopyRuntime interface {
	ForwardExecution(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error)
	ReadyConnection() daemonruntime.Connection
}

func parseCopy(args []string) (copyRequest, bool) {
	flags := quietFlags()
	from, to := flags.String("from", "", ""), flags.String("to", "", "")
	if flags.Parse(args) != nil || flags.NArg() != 2 || !uuid.Canonical(*from) || !uuid.Canonical(*to) || *from == *to || flags.Arg(0) == "" || flags.Arg(1) == "" {
		return copyRequest{}, false
	}
	return copyRequest{*from, *to, flags.Arg(0), flags.Arg(1)}, true
}

func copyCLIResult(data json.RawMessage) error {
	var result copyResult
	if json.Unmarshal(data, &result) != nil || !uuid.Canonical(result.OperationID) || result.Status == "" {
		return errors.New("invalid file copy response")
	}
	if result.Status != temp.CopyComplete {
		return fmt.Errorf("file copy %s: %s", result.OperationID, result.Status)
	}
	return nil
}

func withDaemonCopy(next executionipc.Handler, core daemonCopyRuntime, local string) executionipc.Handler {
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

func runDaemonCopy(ctx context.Context, core daemonCopyRuntime, identity executionipc.Identity, local string, copy copyRequest) (json.RawMessage, error) {
	id := uuid.New()
	ctx, stop := context.WithTimeout(ctx, temp.CopyOperationTimeout)
	defer stop()
	call := func(ctx context.Context, args ...string) (json.RawMessage, error) {
		return core.ForwardExecution(ctx, identity, executionipc.Request{Operation: executionipc.EnvCopy, Args: args})
	}
	open := func(ctx context.Context, target *transport.PeerTarget, endpoint string) (transport.StreamOpener, func(), error) {
		if target == nil || target.EnvironmentID != endpoint {
			return nil, nil, errors.New("invalid file copy target")
		}
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			return nil, nil, executionipc.ErrUnavailable
		}
		peer, release, err := connection.PeerSession(ctx, *target)
		if err != nil {
			return nil, nil, err
		}
		return connection.CopyStreamOpener(peer, *target), release, nil
	}
	result := func(status string) (json.RawMessage, error) {
		return json.Marshal(copyResult{OperationID: id, Status: status})
	}
	args := []string{"start", id, copy.from, copy.to, copy.src, copy.dst}
	if protocol.ValidateExecutionArguments(string(executionipc.EnvCopy), args) != nil {
		return nil, executionipc.ErrInvalidArguments
	}
	admission, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	data, err := call(admission, args...)
	if err != nil {
		if !errors.Is(err, executionipc.ErrForbidden) && !errors.Is(err, executionipc.ErrInvalidArguments) && !errors.Is(err, executionipc.ErrUnavailable) {
			noteEnvNotStarted(ctx, id, call) // No target OPEN was sent even if the target response was lost.
		}
		return nil, err
	}
	var targets struct {
		Read  *transport.PeerTarget `json:"read"`
		Write *transport.PeerTarget `json:"write"`
	}
	if json.Unmarshal(data, &targets) != nil || (copy.from == local) != (targets.Read == nil) || (copy.to == local) != (targets.Write == nil) {
		noteEnvNotStarted(ctx, id, call)
		return result(temp.CopyFailed)
	}
	// Acquire the destination before hashing a potentially large local source.
	var upload transport.StreamOpener
	if targets.Write != nil {
		var release func()
		upload, release, err = open(admission, targets.Write, copy.to)
		if err != nil {
			noteEnvNotStarted(ctx, id, call)
			if errors.Is(err, executionipc.ErrUnavailable) {
				return nil, err
			}
			return result(temp.CopyFailed)
		}
		defer release()
	}
	var source io.ReadCloser
	var size int64
	var digest string
	if targets.Read != nil {
		read, release, openErr := open(admission, targets.Read, copy.from)
		if openErr != nil {
			noteEnvNotStarted(ctx, id, call)
			if errors.Is(openErr, executionipc.ErrUnavailable) {
				return nil, openErr
			}
			return result(temp.CopyFailed)
		}
		defer release()
		cancel()
		source, size, digest, err = transport.OpenCopyRead(ctx, read, id)
	} else {
		cancel()
		source, size, digest, err = transport.OpenLocalCopyRead(ctx, copy.src)
	}
	if err != nil {
		noteEnvNotStarted(ctx, id, call)
		return result(temp.CopyFailed)
	}
	if upload == nil {
		defer source.Close()
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			noteEnvNotStarted(ctx, id, call)
			return nil, executionipc.ErrUnavailable
		}
		return result(connection.PublishLocalCopy(ctx, identity.ExecutionID, identity.ControlID, id, copy.dst, source, size, digest, func(ctx context.Context) error {
			_, err := call(ctx, "publish-local", id)
			return err
		}))
	}
	status, err := transport.UploadCopy(ctx, upload, id, source, size, digest)
	_ = source.Close()
	if err != nil || status == temp.CopyPending || status == temp.CopyUnknown {
		status = awaitEnvOutcome(ctx, id, call).Status
	}
	return result(status)
}
