package transport

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"hash"
	"io"
	"math"
	"os"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

const copyOperationTimeout = temp.CopyOperationTimeout

func copyCarrierDeadline(expiresAt int64) time.Time {
	return time.UnixMilli(expiresAt).Add(targetClockSkew + copyOperationTimeout)
}

type copyGrant struct {
	ExecutionID string `json:"executionId"`
	TurnID      string `json:"turnId"`
	OperationID string `json:"operationId"`
	Mode        string `json:"mode"`
	Path        string `json:"path"`
}

type copyFileOpen struct {
	Mode        string `json:"mode"`
	OperationID string `json:"operationId"`
	Size        *int64 `json:"size,omitempty"`
	SHA256      string `json:"sha256,omitempty"`
}

type copyFileMessage struct {
	Status string `json:"status"`
	Size   *int64 `json:"size,omitempty"`
	SHA256 string `json:"sha256,omitempty"`
}

func (g *copyGrant) valid() bool {
	if g == nil || !uuid.Canonical(g.ExecutionID) || !uuid.Canonical(g.TurnID) || !uuid.Canonical(g.OperationID) {
		return false
	}
	switch g.Mode {
	case "read", "upload":
		return g.Path != ""
	default:
		return false
	}
}

// OpenCopyRead reads the file authorized by a read grant. id is its operation ID.
func OpenCopyRead(ctx context.Context, session *mux.Session, id string) (io.ReadCloser, int64, string, error) {
	if session == nil || !uuid.Canonical(id) {
		return nil, 0, "", errors.New("invalid copy read request")
	}
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	params, _ := json.Marshal(copyFileOpen{Mode: "read", OperationID: id})
	stream, err := session.OpenStream(ctx, "file", params, 2)
	if err != nil {
		cancel()
		return nil, 0, "", err
	}
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	ack, err := stream.WaitOpen(ctx)
	if err != nil {
		stop()
		cancel()
		_ = stream.Reset(mux.Cancel)
		return nil, 0, "", err
	}
	message, err := decodeCopyMessage(ack)
	if err != nil || message.Status != "READ" || message.Size == nil || *message.Size < 0 || !validCopyDigest(message.SHA256) {
		stop()
		cancel()
		_ = stream.Reset(mux.ProtocolError)
		return nil, 0, "", errors.New("invalid copy read acknowledgment")
	}
	if err := stream.CloseWrite(); err != nil {
		stop()
		cancel()
		_ = stream.Reset(mux.Cancel)
		return nil, 0, "", err
	}
	reader := &copyReadCloser{stream: stream, size: *message.Size, digest: message.SHA256, hash: sha256.New(), cancel: cancel, stop: stop}
	return reader, *message.Size, message.SHA256, nil
}

// UploadCopy sends one source stream and never retries publication.
func UploadCopy(ctx context.Context, session *mux.Session, id string, source io.Reader, size int64, digest string) (string, error) {
	if session == nil || source == nil || !uuid.Canonical(id) || size < 0 || size == math.MaxInt64 || !validCopyDigest(digest) {
		return "", errors.New("invalid copy upload request")
	}
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	params, _ := json.Marshal(copyFileOpen{Mode: "upload", OperationID: id, Size: &size, SHA256: digest})
	stream, err := session.OpenStream(ctx, "file", params, 2)
	if err != nil {
		return "", err
	}
	complete := false
	defer func() {
		if !complete {
			_ = stream.Reset(mux.Cancel)
		}
	}()
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	ack, err := stream.WaitOpen(ctx)
	if err != nil {
		return "", err
	}
	message, err := decodeCopyMessage(ack)
	if err != nil {
		return "", err
	}
	if message.Status == "SEND" {
		if _, err := io.Copy(stream, io.LimitReader(source, size+1)); err != nil {
			return "", err
		}
		if err := stream.CloseWrite(); err != nil {
			return "", err
		}
	} else if message.Status == "RESULT" {
		if err := stream.CloseWrite(); err != nil {
			return "", err
		}
	} else {
		return "", errors.New("invalid copy upload acknowledgment")
	}
	result, err := readCopyResult(stream)
	if err != nil {
		return "", err
	}
	complete = true
	return result, nil
}

// OpenLocalCopyRead opens a regular local file and returns its verified metadata.
func OpenLocalCopyRead(ctx context.Context, path string) (io.ReadCloser, int64, string, error) {
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	if err := ctx.Err(); err != nil {
		cancel()
		return nil, 0, "", err
	}
	file, size, digest, err := temp.OpenCopyRead(ctx, path)
	if err != nil {
		cancel()
		return nil, 0, "", err
	}
	if err := ctx.Err(); err != nil {
		cancel()
		return nil, 0, "", errors.Join(err, file.Close())
	}
	stop := context.AfterFunc(ctx, func() { _ = file.Close() })
	return &localCopyReadCloser{File: file, stop: stop, cancel: cancel}, size, digest, nil
}

// PublishLocalCopy uses the same target operation receipt as a relay upload.
func (c *ControlConnection) PublishLocalCopy(ctx context.Context, execution, turn, id, path string, source io.Reader, size int64, digest string, authorize func(context.Context) error) string {
	if c.temporary == nil || source == nil {
		return temp.CopyUnknown
	}
	if status, started := c.temporary.BeginCopy(execution, turn, id); !started {
		return status
	}
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	status := temp.PublishCopy(path, &copyContextReader{ctx: ctx, reader: source}, size, digest, func() bool {
		return ctx.Err() == nil && authorize(ctx) == nil && ctx.Err() == nil
	})
	c.temporary.FinishCopy(execution, turn, id, status)
	return status
}

func serveCopyFileUntil(ctx context.Context, stream *mux.Stream, grant *copyGrant, outcomes *temp.Manager, carrierDeadline time.Time) {
	if carrierDeadline.IsZero() {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	ctx, cancel := context.WithDeadline(ctx, carrierDeadline.Add(targetEvidenceTail))
	defer cancel()
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	var open copyFileOpen
	if stream.Type() != "file" || stream.Priority() != 2 || len(stream.Params()) > 2048 ||
		!decodeBoundCopyOpen(stream.Params(), &open) || !grant.valid() || open.OperationID != grant.OperationID || open.Mode != grant.Mode {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	switch grant.Mode {
	case "read":
		if !time.Now().Before(carrierDeadline) {
			_ = stream.Reset(mux.RefusedStream)
			return
		}
		if open.Size != nil || open.SHA256 != "" {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		read, cancelRead := context.WithDeadline(ctx, carrierDeadline)
		defer cancelRead()
		stopRead := context.AfterFunc(read, func() { _ = stream.Reset(mux.Timeout) })
		defer stopRead()
		defer context.AfterFunc(stream.Context(), cancelRead)()
		file, size, digest, err := temp.OpenCopyRead(read, grant.Path)
		if err != nil {
			rejectCopyFile(stream, temp.CopyFailed)
			return
		}
		defer file.Close()
		if !ackCopyFile(stream, copyFileMessage{Status: "READ", Size: &size, SHA256: digest}) {
			return
		}
		if _, err := io.CopyN(stream, file, size); err != nil {
			_ = stream.Reset(mux.InternalError)
			return
		}
		if stream.CloseWrite() == nil {
			awaitTempFileFIN(stream)
		}
	case "upload":
		retainUntil := carrierDeadline.Add(5 * time.Minute)
		if !time.Now().Before(carrierDeadline) {
			if time.Now().Before(carrierDeadline.Add(targetEvidenceTail)) {
				status := outcomes.RecordCopyNotStarted(grant.ExecutionID, grant.TurnID, grant.OperationID, retainUntil)
				replyStoredCopyResult(stream, status)
			} else {
				_ = stream.Reset(mux.RefusedStream)
			}
			return
		}
		if open.Size == nil || *open.Size < 0 || *open.Size == math.MaxInt64 || !validCopyDigest(open.SHA256) {
			status := outcomes.RecordCopyNotStarted(grant.ExecutionID, grant.TurnID, grant.OperationID, retainUntil)
			replyStoredCopyResult(stream, status)
			return
		}
		status, started := outcomes.BeginCopyUntil(grant.ExecutionID, grant.TurnID, grant.OperationID, retainUntil)
		if !started {
			replyStoredCopyResult(stream, status)
			return
		}
		finished := false
		defer func() {
			if !finished {
				outcomes.FinishCopy(grant.ExecutionID, grant.TurnID, grant.OperationID, temp.CopyFailed)
			}
		}()
		if !time.Now().Before(carrierDeadline) || !ackCopyFile(stream, copyFileMessage{Status: "SEND"}) {
			outcomes.FinishCopy(grant.ExecutionID, grant.TurnID, grant.OperationID, temp.CopyNotStarted)
			finished = true
			_ = stream.Reset(mux.Timeout)
			return
		}
		transferCtx, cancelTransfer := context.WithDeadline(ctx, carrierDeadline)
		stopTransfer := context.AfterFunc(transferCtx, func() { _ = stream.Reset(mux.Timeout) })
		status = temp.PublishCopy(grant.Path, &copyContextReader{ctx: transferCtx, reader: stream}, *open.Size, open.SHA256, func() bool {
			return transferCtx.Err() == nil && stream.Context().Err() == nil && time.Now().Before(carrierDeadline)
		})
		stopTransfer()
		cancelTransfer()
		outcomes.FinishCopy(grant.ExecutionID, grant.TurnID, grant.OperationID, status)
		finished = true
		writeCopyResult(stream, status)
	}
}

func decodeBoundCopyOpen(params []byte, open *copyFileOpen) bool {
	decoder := json.NewDecoder(bytes.NewReader(params))
	decoder.DisallowUnknownFields()
	return decoder.Decode(open) == nil && decoder.Decode(new(any)) == io.EOF && uuid.Canonical(open.OperationID)
}

func decodeCopyMessage(encoded []byte) (copyFileMessage, error) {
	var message copyFileMessage
	decoder := json.NewDecoder(bytes.NewReader(encoded))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&message) != nil || decoder.Decode(new(any)) != io.EOF || message.Status == "" {
		return copyFileMessage{}, errors.New("invalid copy file message")
	}
	return message, nil
}

func validCopyDigest(value string) bool {
	decoded, err := hex.DecodeString(value)
	return err == nil && len(decoded) == sha256.Size && hex.EncodeToString(decoded) == value
}

func readCopyResult(stream *mux.Stream) (string, error) {
	encoded, err := io.ReadAll(io.LimitReader(stream, 2049))
	if err != nil {
		return "", err
	}
	if len(encoded) > 2048 {
		return "", errors.New("copy file result too large")
	}
	message, err := decodeCopyMessage(encoded)
	if err != nil || !validCopyStatus(message.Status) {
		return "", errors.New("invalid copy status result")
	}
	return message.Status, nil
}

func replyStoredCopyResult(stream *mux.Stream, status string) {
	if status == temp.CopyUnknown {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if ackCopyFile(stream, copyFileMessage{Status: "RESULT"}) && awaitTempFileFIN(stream) {
		writeCopyResult(stream, status)
	}
}

func validCopyStatus(status string) bool {
	switch status {
	case temp.CopyComplete, temp.CopyDestinationExists, temp.CopySizeMismatch, temp.CopyDigestMismatch,
		temp.CopyFailed, temp.CopyPending, temp.CopyUnknown, temp.CopyNotStarted:
		return true
	default:
		return false
	}
}

func writeCopyResult(stream *mux.Stream, status string) {
	if json.NewEncoder(stream).Encode(copyFileMessage{Status: status}) != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	_ = stream.CloseWrite()
}

func rejectCopyFile(stream *mux.Stream, status string) {
	if ackCopyFile(stream, copyFileMessage{Status: "RESULT"}) && awaitTempFileFIN(stream) {
		writeCopyResult(stream, status)
	}
}

func ackCopyFile(stream *mux.Stream, message copyFileMessage) bool {
	encoded, err := json.Marshal(message)
	return err == nil && stream.Accept(encoded) == nil
}

type copyReadCloser struct {
	stream *mux.Stream
	size   int64
	read   int64
	digest string
	hash   hash.Hash
	cancel context.CancelFunc
	stop   func() bool
	done   bool
}

func (r *copyReadCloser) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	if r.done {
		return 0, io.EOF
	}
	if r.read < r.size {
		if int64(len(p)) > r.size-r.read {
			p = p[:r.size-r.read]
		}
		n, err := r.stream.Read(p)
		if n > 0 {
			r.read += int64(n)
			_, _ = r.hash.Write(p[:n])
		}
		if err != nil && err != io.EOF {
			return n, err
		}
		if err == io.EOF && r.read != r.size {
			return n, errors.New("copy source ended before declared size")
		}
		if n > 0 {
			return n, nil
		}
	}
	var extra [1]byte
	n, err := r.stream.Read(extra[:])
	if n != 0 || err != io.EOF {
		return 0, errors.New("copy source exceeded declared size or omitted FIN")
	}
	digest := hex.EncodeToString(r.hash.Sum(nil))
	if digest != r.digest {
		return 0, errors.New("copy source digest mismatch")
	}
	r.done = true
	r.stop()
	r.cancel()
	return 0, io.EOF
}

func (r *copyReadCloser) Close() error {
	if !r.done {
		_ = r.stream.Reset(mux.Cancel)
	}
	r.stop()
	r.cancel()
	return nil
}

type localCopyReadCloser struct {
	*os.File
	stop   func() bool
	cancel context.CancelFunc
}

func (r *localCopyReadCloser) Close() error {
	r.stop()
	r.cancel()
	return r.File.Close()
}

type copyContextReader struct {
	ctx    context.Context
	reader io.Reader
}

func (r *copyContextReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.reader.Read(p)
}
