package transport

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

// tempFileGrant comes from the ticket authority, never the inner stream.
// An upload grant authorizes both upload and status for exactly one operation.
type tempFileGrant struct {
	cwd, operationID, key string
	entryID               string // set instead of upload fields for a read grant
}

// The reporter is bound to the authenticated control connection and ticket.
// A host publication is not a browser receipt until the reporter succeeds.
type tempPublicationReporter func(context.Context, temp.Receipt, string, string) (string, error)

type tempFileOpen struct {
	Mode        string `json:"mode"`
	OperationID string `json:"operationId"`
	Name        string `json:"name"`
	Size        *int64 `json:"size"`
	SHA256      string `json:"sha256"`
	MediaType   string `json:"mediaType"`
}

type tempFileMessage struct {
	Status    string `json:"status"`
	ReceiptID string `json:"receiptId,omitempty"`
	Size      *int64 `json:"size,omitempty"`
	SHA256    string `json:"sha256,omitempty"`
}

func serveTempFile(ctx context.Context, stream *mux.Stream, manager *temp.Manager, grant tempFileGrant, report tempPublicationReporter) {
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	var open tempFileOpen
	params := stream.Params()
	if stream.Type() != "file" || stream.Priority() != 2 || len(params) > 2048 ||
		!decodeTempFileOpen(params, &open) {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if open.Mode == "read" && grant.entryID != "" && open.OperationID == "" {
		if serveTempRead(stream, manager, grant.entryID) {
			awaitTempFileFIN(stream)
		}
		return
	}
	if (open.Mode != "upload" && open.Mode != "status") || grant.entryID != "" ||
		grant.key == "" || report == nil || !uuid.Canonical(open.OperationID) || open.OperationID != grant.operationID {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	var receipt temp.Receipt
	var err error
	name, media := open.Name, open.MediaType
	if open.Mode == "status" {
		receipt, name, media, err = manager.LookupUpload(grant.key)
	} else {
		upload := temp.Upload{Key: grant.key, MediaType: media, Size: *open.Size, SHA256: open.SHA256}
		writer, existing, reserveErr := manager.ReserveUpload(grant.cwd, name, upload)
		if writer != nil {
			defer writer.Close()
			if !ackTempFile(stream, tempFileMessage{Status: "SEND"}) {
				return
			}
			receipt, err = stageTempFile(stream, writer, upload)
			finishTempFile(ctx, stream, manager, report, receipt, name, media, errors.Join(err, writer.Close()))
			return
		}
		err = reserveErr
		if existing != nil {
			receipt = *existing
		}
	}
	if err != nil {
		rejectTempFile(stream, err)
		return
	}
	if ackTempFile(stream, tempFileMessage{Status: "RESULT"}) && awaitTempFileFIN(stream) {
		finishTempFile(ctx, stream, manager, report, receipt, name, media, nil)
	}
}

func decodeTempFileOpen(params []byte, open *tempFileOpen) bool {
	d := json.NewDecoder(bytes.NewReader(params))
	d.DisallowUnknownFields()
	if d.Decode(open) != nil || d.Decode(new(any)) != io.EOF {
		return false
	}
	if open.Mode == "upload" {
		return open.Size != nil
	}
	return open.Size == nil && open.Name == "" && open.MediaType == "" && open.SHA256 == ""
}

func stageTempFile(stream io.Reader, writer *temp.Writer, upload temp.Upload) (temp.Receipt, error) {
	// Limit the copy to the declaration and require FIN immediately after. No
	// oversized bytes enter .part, even if the sender keeps the stream open.
	if _, err := io.Copy(writer, io.LimitReader(stream, upload.Size)); err != nil {
		return temp.Receipt{}, err
	}
	var extra [1]byte
	if n, err := io.ReadFull(stream, extra[:]); n != 0 || err != io.EOF {
		if n != 0 {
			return temp.Receipt{}, temp.ErrUploadSize
		}
		return temp.Receipt{}, err
	}
	var digest [sha256.Size]byte
	_, _ = hex.Decode(digest[:], []byte(upload.SHA256)) // ReserveUpload validated the digest.
	return writer.Publish(upload.Size, digest)
}

func serveTempRead(stream *mux.Stream, manager *temp.Manager, entryID string) bool {
	file, receipt, release, err := manager.OpenRead(entryID)
	if err != nil {
		// An authorized receipt refers to a prior publication. If this host
		// no longer has its manifest record, the file is unavailable here.
		if errors.Is(err, temp.ErrNotPublished) {
			err = temp.ErrRemoved
		}
		rejectTempFile(stream, err)
		return false
	}
	defer release()
	defer file.Close()
	if !ackTempFile(stream, tempFileMessage{Status: "READ", Size: &receipt.Size, SHA256: receipt.SHA256}) {
		return false
	}
	if _, err := io.CopyN(stream, file, receipt.Size); err != nil {
		_ = stream.Reset(mux.InternalError)
		return false
	}
	return stream.CloseWrite() == nil
}

func finishTempFile(ctx context.Context, stream *mux.Stream, manager *temp.Manager, report tempPublicationReporter, receipt temp.Receipt, name, media string, err error) {
	if err == nil {
		var release func()
		release, err = manager.AcquireRead(receipt.EntryID)
		if err == nil {
			defer release()
		}
	}
	message := tempFileMessage{Status: tempFileStatus(err)}
	if err == nil {
		receipt.RelativePath = filepath.ToSlash(receipt.RelativePath)
		if id, reportErr := report(ctx, receipt, name, media); reportErr == nil && uuid.Canonical(id) {
			message = tempFileMessage{Status: "COMPLETE", ReceiptID: id}
		} else {
			message.Status = "REPORT_UNAVAILABLE"
		}
	}
	if err := json.NewEncoder(stream).Encode(message); err != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	_ = stream.CloseWrite()
}

func rejectTempFile(stream *mux.Stream, err error) {
	if ackTempFile(stream, tempFileMessage{Status: tempFileStatus(err)}) {
		_ = stream.CloseWrite()
		awaitTempFileFIN(stream)
	}
}

func awaitTempFileFIN(stream *mux.Stream) bool {
	var extra [1]byte
	if _, err := io.ReadFull(stream, extra[:]); err != io.EOF {
		_ = stream.Reset(mux.Cancel)
		return false
	}
	return true
}

func ackTempFile(stream *mux.Stream, message tempFileMessage) bool {
	encoded, err := json.Marshal(message)
	return err == nil && stream.Accept(encoded) == nil
}

func tempFileStatus(err error) string {
	switch {
	case errors.Is(err, temp.ErrQuota):
		return "QUOTA_EXCEEDED"
	case errors.Is(err, temp.ErrUploadConflict):
		return "OPERATION_CONFLICT"
	case errors.Is(err, temp.ErrUploadBusy):
		return "IN_PROGRESS"
	case errors.Is(err, temp.ErrUploadInput):
		return "INVALID_METADATA"
	case errors.Is(err, temp.ErrUploadSize):
		return "SIZE_MISMATCH"
	case errors.Is(err, temp.ErrUploadDigest):
		return "DIGEST_MISMATCH"
	case errors.Is(err, temp.ErrUploadMedia):
		return "INVALID_MEDIA"
	case errors.Is(err, temp.ErrExpired):
		return "EXPIRED"
	case errors.Is(err, temp.ErrRemoved), errors.Is(err, os.ErrNotExist):
		return "REMOVED"
	case errors.Is(err, temp.ErrNotPublished):
		return "NOT_PUBLISHED"
	default:
		return "FAILED"
	}
}
