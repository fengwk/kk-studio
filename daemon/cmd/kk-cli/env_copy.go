package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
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
	report := func(evidence string) {
		ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		if _, err := call(ctx, evidence, id); err != nil {
			slog.Warn("file copy exit evidence was not accepted", "operationId", id)
		}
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
			report("not-started") // No target OPEN was sent even if the ticket response was lost.
		}
		return nil, err
	}
	var tickets struct {
		ReadTicket  *transport.RelayTicket `json:"readTicket"`
		WriteTicket *transport.RelayTicket `json:"writeTicket"`
	}
	if json.Unmarshal(data, &tickets) != nil || (copy.from == local) != (tickets.ReadTicket == nil) || (copy.to == local) != (tickets.WriteTicket == nil) {
		report("not-started")
		return result(temp.CopyFailed)
	}
	// Open the upload carrier before potentially hashing a large source file, so
	// both short-lived tickets are consumed before their admission deadline.
	var upload *mux.Session
	if tickets.WriteTicket != nil {
		upload, err = open(admission, tickets.WriteTicket, copy.to)
		if err != nil {
			report("not-started")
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
			report("not-started")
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
		report("not-started")
		return result(temp.CopyFailed)
	}
	defer source.Close()
	if upload == nil {
		status := transport.PublishLocalCopy(ctx, copy.dst, source, size, digest)
		report("exit")
		return result(status)
	}
	status, err := transport.UploadCopy(ctx, upload, id, source, size, digest)
	_ = upload.Close()
	if err != nil || status == temp.CopyPending {
		status = reconcileCopy(ctx, id, func(ctx context.Context) (*mux.Session, error) {
			data, err := call(ctx, "status", id, copy.from, copy.to)
			if err != nil {
				return nil, err
			}
			var ticket transport.RelayTicket
			if err := json.Unmarshal(data, &ticket); err != nil {
				return nil, err
			}
			return open(ctx, &ticket, copy.to)
		})
	}
	if status != temp.CopyUnknown {
		report("exit")
	}
	return result(status)
}

func reconcileCopy(ctx context.Context, id string, open func(context.Context) (*mux.Session, error)) string {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	for {
		session, err := open(ctx)
		if err != nil {
			return temp.CopyUnknown
		}
		status, err := transport.QueryCopy(ctx, session, id)
		_ = session.Close()
		if err != nil {
			return temp.CopyUnknown
		}
		if status != temp.CopyPending {
			return status
		}
		timer := time.NewTimer(250 * time.Millisecond)
		select {
		case <-timer.C:
		case <-ctx.Done():
			timer.Stop()
			return temp.CopyUnknown
		}
	}
}
