package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strconv"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/transport"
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

func copyCLIResult(data json.RawMessage) error {
	var result copyResult
	if json.Unmarshal(data, &result) != nil || !id.Valid(result.OperationID) || result.Status == "" {
		return errors.New("invalid file copy response")
	}
	if result.Status != temp.CopyComplete {
		return fmt.Errorf("file copy %s: %s", result.OperationID, result.Status)
	}
	return nil
}

func runDaemonCopy(ctx context.Context, core daemonCopyRuntime, identity executionipc.Identity, local int64, copy copyRequest) (json.RawMessage, error) {
	localID := strconv.FormatInt(local, 10)
	ctx, stop := context.WithTimeout(ctx, temp.CopyOperationTimeout)
	defer stop()
	call := func(ctx context.Context, args ...string) (json.RawMessage, error) {
		return core.ForwardExecution(ctx, identity, executionipc.Request{Operation: executionipc.EnvCopy, Args: args})
	}
	open := func(ctx context.Context, target *transport.PeerTarget, endpoint string) (transport.StreamOpener, func(), error) {
		if target == nil || strconv.FormatInt(target.EnvironmentID, 10) != endpoint {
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
	if local <= 0 || copy.from == copy.to || !protocol.ValidExecutionValue("ABS_PATH", copy.src) || !protocol.ValidExecutionValue("ABS_PATH", copy.dst) {
		return nil, executionipc.ErrInvalidArguments
	}
	admission, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	targets, number, err := startEnv(ctx, admission, executionipc.EnvCopy, call, copy.from, copy.to, copy.src, copy.dst)
	if err != nil {
		return nil, err
	}
	ref := targets.OperationID
	result := func(status string) (json.RawMessage, error) {
		switch status {
		case temp.CopyComplete, temp.CopyFailed, temp.CopyNotStarted, temp.CopyDestinationExists, temp.CopyDigestMismatch, temp.CopySizeMismatch:
		default:
			status = temp.CopyUnknown
		}
		return json.Marshal(copyResult{OperationID: ref, Status: status})
	}
	if targets.Status != "" {
		return result(targets.Status)
	}
	if targets.Target != nil || (copy.from == localID) != (targets.Read == nil) || (copy.to == localID) != (targets.Write == nil) {
		noteEnvNotStarted(ctx, ref, call)
		return result(temp.CopyFailed)
	}
	// Acquire the destination before hashing a potentially large local source.
	var upload transport.StreamOpener
	if targets.Write != nil {
		var release func()
		upload, release, err = open(admission, targets.Write, copy.to)
		if err != nil {
			noteEnvNotStarted(ctx, ref, call)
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
			noteEnvNotStarted(ctx, ref, call)
			if errors.Is(openErr, executionipc.ErrUnavailable) {
				return nil, openErr
			}
			return result(temp.CopyFailed)
		}
		defer release()
		cancel()
		source, size, digest, err = transport.OpenCopyRead(ctx, read, number)
	} else {
		cancel()
		source, size, digest, err = transport.OpenLocalCopyRead(ctx, copy.src)
	}
	if err != nil {
		noteEnvNotStarted(ctx, ref, call)
		return result(temp.CopyFailed)
	}
	if upload == nil {
		defer source.Close()
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			noteEnvNotStarted(ctx, ref, call)
			return nil, executionipc.ErrUnavailable
		}
		return result(connection.PublishLocalCopy(ctx, identity.ExecutionID, identity.ControlID, number, copy.dst, source, size, digest, func(ctx context.Context) error {
			data, err := call(ctx, "publish-local", ref)
			var permit struct {
				Authorized bool `json:"authorized"`
			}
			if err == nil && (json.Unmarshal(data, &permit) != nil || !permit.Authorized) {
				return executionipc.ErrForbidden
			}
			return err
		}))
	}
	status, err := transport.UploadCopy(ctx, upload, number, source, size, digest)
	_ = source.Close()
	if err != nil || status == temp.CopyPending || status == temp.CopyUnknown {
		status = awaitEnvOutcome(ctx, ref, call).Status
	}
	return result(status)
}
