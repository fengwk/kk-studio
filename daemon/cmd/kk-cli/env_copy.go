package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/transport"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

type copyRequest struct{ from, to, src, dst string }

type copyResult struct {
	OperationID string `json:"operationId"`
	Status      string `json:"status"`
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

func withDaemonCopy(next executionipc.Handler, core *daemonruntime.Runtime, local string) executionipc.Handler {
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

func runDaemonCopy(ctx context.Context, core *daemonruntime.Runtime, identity executionipc.Identity, local string, copy copyRequest) (json.RawMessage, error) {
	id := uuid.New()
	ctx, stop := context.WithTimeout(ctx, temp.CopyOperationTimeout)
	defer stop()
	call := func(ctx context.Context, args ...string) (json.RawMessage, error) {
		return core.ForwardExecution(ctx, identity, executionipc.Request{Operation: executionipc.EnvCopy, Args: args})
	}
	open := func(ctx context.Context, ticket *transport.RelayTicket, endpoint string) (*mux.Session, error) {
		if ticket == nil || ticket.TargetEnvironmentID != endpoint {
			return nil, errors.New("invalid file copy ticket")
		}
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			return nil, executionipc.ErrUnavailable
		}
		return connection.OpenRelay(ctx, *ticket, "FILE", func(ctx context.Context, ref string) (transport.RelayTicket, error) {
			return decodeRelayTicket(call(ctx, "relocate", ref))
		})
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
			noteEnvNotStarted(ctx, id, call) // No target OPEN was sent even if the ticket response was lost.
		}
		return nil, err
	}
	var tickets struct {
		ReadTicket  *transport.RelayTicket `json:"readTicket"`
		WriteTicket *transport.RelayTicket `json:"writeTicket"`
	}
	if json.Unmarshal(data, &tickets) != nil || (copy.from == local) != (tickets.ReadTicket == nil) || (copy.to == local) != (tickets.WriteTicket == nil) {
		noteEnvNotStarted(ctx, id, call)
		return result(temp.CopyFailed)
	}
	// Open the upload carrier before potentially hashing a large source file, so
	// both short-lived tickets are consumed before their admission deadline.
	var upload *mux.Session
	if tickets.WriteTicket != nil {
		upload, err = open(admission, tickets.WriteTicket, copy.to)
		if err != nil {
			noteEnvNotStarted(ctx, id, call)
			return result(temp.CopyFailed)
		}
		defer upload.Close()
	}
	var source io.ReadCloser
	var size int64
	var digest string
	if tickets.ReadTicket != nil {
		read, openErr := open(admission, tickets.ReadTicket, copy.from)
		if openErr != nil {
			if upload != nil {
				_ = upload.Close()
			}
			noteEnvNotStarted(ctx, id, call)
			return result(temp.CopyFailed)
		}
		defer read.Close()
		cancel()
		source, size, digest, err = transport.OpenCopyRead(ctx, read, id)
	} else {
		cancel()
		source, size, digest, err = transport.OpenLocalCopyRead(ctx, copy.src)
	}
	if err != nil {
		if upload != nil {
			_ = upload.Close()
		}
		noteEnvNotStarted(ctx, id, call)
		return result(temp.CopyFailed)
	}
	if upload == nil {
		defer source.Close()
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			noteEnvNotStarted(ctx, id, call)
			return result(temp.CopyFailed)
		}
		return result(connection.PublishLocalCopy(ctx, identity.ExecutionID, identity.TurnID, id, copy.dst, source, size, digest, func(ctx context.Context) error {
			_, err := call(ctx, "publish-local", id)
			return err
		}))
	}
	status, err := transport.UploadCopy(ctx, upload, id, source, size, digest)
	_ = source.Close()
	_ = upload.Close()
	if err != nil || status == temp.CopyPending || status == temp.CopyUnknown {
		status = awaitEnvOutcome(ctx, id, call).Status
	}
	return result(status)
}
