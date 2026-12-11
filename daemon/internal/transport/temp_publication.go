package transport

import (
	"context"
	"errors"
	"path/filepath"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

// relayFile is supplied by the authenticated outer Studio, never inner OPEN.
type relayFile struct {
	CWD         string `json:"cwd"`
	OperationID string `json:"operationId"`
	Key         string `json:"operationKey"`
	EntryID     string `json:"managedEntryId"`
}

func (c *ControlConnection) serveRelayTempFile(ctx context.Context, stream *mux.Stream, request relayRequest) {
	if request.CopyGrant != nil {
		if request.File != nil || c.temporary == nil {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		carrierDeadline := copyCarrierDeadline(request.ExpiresAt)
		serveCopyFileUntil(ctx, stream, request.CopyGrant, c.temporary, carrierDeadline)
		return
	}
	file := request.File
	if c.temporary == nil || file == nil {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	if file.EntryID != "" {
		if !uuid.Canonical(file.EntryID) || file.OperationID != "" || file.Key != "" || file.CWD != "" {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		serveTempFile(ctx, stream, c.temporary, tempFileGrant{entryID: file.EntryID}, nil)
		return
	}
	if !filepath.IsAbs(file.CWD) || !uuid.Canonical(file.OperationID) || file.Key == "" {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	serveTempFile(ctx, stream, c.temporary, tempFileGrant{cwd: file.CWD, operationID: file.OperationID, key: file.Key},
		func(ctx context.Context, receipt temp.Receipt, name, media string) (string, error) {
			return c.reportTempPublication(ctx, &protocol.TempPublication{
				RequestId: uuid.New(), TicketRef: request.TicketRef, OperationId: file.OperationID,
				ManagedEntryId: receipt.EntryID, Filename: name, MediaType: media, SizeBytes: &receipt.Size,
				Sha256: receipt.SHA256, RelativePath: receipt.RelativePath, ExpiresAtMs: receipt.ExpiresAt.UnixMilli(),
			})
		})
}

func (c *ControlConnection) reportTempPublication(ctx context.Context, publication *protocol.TempPublication) (string, error) {
	if err := ctx.Err(); err != nil {
		return "", err
	}
	result := make(chan string, 1)
	c.publications.Store(publication.RequestId, result)
	defer c.publications.Delete(publication.RequestId)
	// The shared control writer belongs to the daemon connection. Canceling
	// one relay must not reset that stream (which also carries heartbeats).
	if err := c.SendBusiness(c.ctx, &protocol.Envelope{
		MessageType: protocol.MessageType_TEMP_PUBLICATION, EnvironmentId: &c.environmentID,
		Payload: &protocol.Envelope_TempPublication{TempPublication: publication},
	}); err != nil {
		return "", err
	}
	timer := time.NewTimer(controlStreamTimeout)
	defer timer.Stop()
	select {
	case id := <-result:
		if id == "" {
			return "", errors.New("the Temp publication was not registered by Studio")
		}
		return id, nil
	case <-ctx.Done():
		return "", ctx.Err()
	case <-c.ctx.Done():
		return "", c.ctx.Err()
	case <-timer.C:
		return "", context.DeadlineExceeded
	}
}
