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

const copyOperationTimeout = 30 * time.Minute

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
	case "status":
		return g.Path == ""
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

// UploadCopy sends one source stream. If its receipt is lost, query the same id
// with QueryCopy; this method never retries an upload or hides that ambiguity.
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

// QueryCopy fetches the target's terminal upload outcome without starting data transfer.
func QueryCopy(ctx context.Context, session *mux.Session, id string) (string, error) {
	if session == nil || !uuid.Canonical(id) {
		return "", errors.New("invalid copy status request")
	}
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	params, _ := json.Marshal(copyFileOpen{Mode: "status", OperationID: id})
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
	if err != nil || message.Status != "RESULT" {
		return "", errors.New("invalid copy status acknowledgment")
	}
	if err := stream.CloseWrite(); err != nil {
		return "", err
	}
	status, err := readCopyResult(stream)
	if err == nil {
		complete = true
	}
	return status, err
}

// OpenLocalCopyRead opens a regular local file and returns its verified metadata.
func OpenLocalCopyRead(ctx context.Context, path string) (io.ReadCloser, int64, string, error) {
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	if err := ctx.Err(); err != nil {
		cancel()
		return nil, 0, "", err
	}
	file, size, digest, err := temp.OpenCopyRead(path)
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

// PublishLocalCopy atomically publishes verified bytes at the sibling path.
func PublishLocalCopy(ctx context.Context, path string, source io.Reader, size int64, digest string) string {
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	if source == nil || ctx.Err() != nil {
		return temp.CopyFailed
	}
	return temp.PublishCopy(path, &copyContextReader{ctx: ctx, reader: source}, size, digest)
}

func serveCopyFile(ctx context.Context, stream *mux.Stream, grant *copyGrant, outcomes *temp.Manager) {
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	var open copyFileOpen
	if stream.Type() != "file" || stream.Priority() != 2 || len(stream.Params()) > 2048 ||
		!decodeCopyOpen(stream.Params(), &open) || !grant.valid() || open.OperationID != grant.OperationID || open.Mode != grant.Mode {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	switch grant.Mode {
	case "read":
		if open.Size != nil || open.SHA256 != "" {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		file, size, digest, err := temp.OpenCopyRead(grant.Path)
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
	case "status":
		if open.Size != nil || open.SHA256 != "" || !ackCopyFile(stream, copyFileMessage{Status: "RESULT"}) || !awaitTempFileFIN(stream) {
			return
		}
		writeCopyResult(stream, outcomes.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID))
	case "upload":
		if open.Size == nil || *open.Size < 0 || *open.Size == math.MaxInt64 || !validCopyDigest(open.SHA256) {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		status, started := outcomes.BeginCopy(grant.ExecutionID, grant.TurnID, grant.OperationID)
		if !started {
			if ackCopyFile(stream, copyFileMessage{Status: "RESULT"}) && awaitTempFileFIN(stream) {
				writeCopyResult(stream, status)
			}
			return
		}
		finished := false
		defer func() {
			if !finished {
				outcomes.FinishCopy(grant.ExecutionID, grant.TurnID, grant.OperationID, temp.CopyFailed)
			}
		}()
		if !ackCopyFile(stream, copyFileMessage{Status: "SEND"}) {
			return
		}
		status = temp.PublishCopy(grant.Path, stream, *open.Size, open.SHA256)
		outcomes.FinishCopy(grant.ExecutionID, grant.TurnID, grant.OperationID, status)
		finished = true
		if status != temp.CopySizeMismatch && status != temp.CopyDigestMismatch && status != temp.CopyFailed && status != temp.CopyDestinationExists && status != temp.CopyComplete {
			status = temp.CopyFailed
		}
		writeCopyResult(stream, status)
	}
}

func decodeCopyOpen(params []byte, open *copyFileOpen) bool {
	decoder := json.NewDecoder(bytes.NewReader(params))
	decoder.DisallowUnknownFields()
	if decoder.Decode(open) != nil || decoder.Decode(new(any)) != io.EOF || !uuid.Canonical(open.OperationID) {
		return false
	}
	switch open.Mode {
	case "read", "status":
		return open.Size == nil && open.SHA256 == ""
	case "upload":
		return open.Size != nil && *open.Size >= 0 && *open.Size < math.MaxInt64 && validCopyDigest(open.SHA256)
	default:
		return false
	}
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

func validCopyStatus(status string) bool {
	switch status {
	case temp.CopyComplete, temp.CopyDestinationExists, temp.CopySizeMismatch, temp.CopyDigestMismatch,
		temp.CopyFailed, temp.CopyPending, temp.CopyUnknown:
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
