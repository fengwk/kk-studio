package transport

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"hash"
	"io"
	"math"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const copyOperationTimeout = temp.CopyOperationTimeout

type StreamOpener interface {
	OpenStream(context.Context, string, []byte, uint8) (*mux.Stream, error)
}

type peerCopyOpener struct {
	connection *ControlConnection
	key        []byte
	acquired   *mux.Session
	allowP2P   bool
}

// CopyStreamOpener opens copy streams on the selected route. The caller keeps its peer lease.
func (c *ControlConnection) CopyStreamOpener(acquired *mux.Session, target PeerTarget) StreamOpener {
	return peerCopyOpener{c, acquired.PeerStatic(), acquired, target.P2P != nil}
}

func (p peerCopyOpener) selected() *mux.Session {
	session, route := p.connection.currentPeer(p.key)
	if route == peerP2P && !p.allowP2P {
		return nil
	}
	return session
}

func (p peerCopyOpener) OpenStream(ctx context.Context, name string, params []byte, priority uint8) (*mux.Stream, error) {
	session := p.selected()
	if session == nil {
		session = p.acquired
	}
	stream, err := session.OpenStream(ctx, name, params, priority)
	if stream == nil && err != nil && ctx.Err() == nil {
		// With no assigned stream, Mux did not dispatch OPEN. Never retry errors
		// from WaitOpen or the transfer itself: the peer may have admitted them.
		if replacement := p.selected(); replacement != nil && replacement != session {
			return replacement.OpenStream(ctx, name, params, priority)
		}
	}
	return stream, err
}

// OpenCopyRead reads the file authorized by the copy grant identified by id.
func OpenCopyRead(ctx context.Context, session StreamOpener, id string) (io.ReadCloser, int64, string, error) {
	if session == nil || !uuid.Canonical(id) {
		return nil, 0, "", errors.New("invalid copy read request")
	}
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	stream, err := openFileStream(ctx, session, id, &protocol.FileOpen{Mode: "read"})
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
	message, err := decodeFileReply(ack)
	if err != nil || message.GetStatus() != "READ" || message.Size == nil || *message.Size < 0 || !validCopyDigest(message.GetSha256()) {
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
	reader := &copyReadCloser{stream: stream, size: *message.Size, digest: message.GetSha256(), hash: sha256.New(), cancel: cancel, stop: stop}
	return reader, *message.Size, message.GetSha256(), nil
}

// UploadCopy sends one source stream and never retries publication.
func UploadCopy(ctx context.Context, session StreamOpener, id string, source io.Reader, size int64, digest string) (string, error) {
	if session == nil || source == nil || !uuid.Canonical(id) || size < 0 || size == math.MaxInt64 || !validCopyDigest(digest) {
		return "", errors.New("invalid copy upload request")
	}
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	stream, err := openFileStream(ctx, session, id, &protocol.FileOpen{Mode: "upload", Size: &size, Sha256: digest})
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
	message, err := decodeFileReply(ack)
	if err != nil {
		return "", err
	}
	if message.GetStatus() == "SEND" {
		if _, err := io.Copy(stream, io.LimitReader(source, size+1)); err != nil {
			return "", err
		}
		if err := stream.CloseWrite(); err != nil {
			return "", err
		}
	} else if message.GetStatus() == "RESULT" {
		if err := stream.CloseWrite(); err != nil {
			return "", err
		}
	} else {
		return "", errors.New("invalid copy upload acknowledgment")
	}
	result, err := readFileReply(stream)
	if err != nil || !validCopyStatus(result.GetStatus()) {
		return "", errors.New("invalid copy status result")
	}
	complete = true
	return result.GetStatus(), nil
}

func openFileStream(ctx context.Context, session StreamOpener, reference string, open *protocol.FileOpen) (*mux.Stream, error) {
	params, err := proto.Marshal(open)
	if err != nil {
		return nil, err
	}
	outer, err := proto.Marshal(&protocol.EndToEndOpen{Reference: reference, Params: params})
	if err != nil {
		return nil, err
	}
	return session.OpenStream(ctx, "file", outer, 2)
}

func decodeFileReply(encoded []byte) (*protocol.FileReply, error) {
	reply := new(protocol.FileReply)
	if err := proto.Unmarshal(encoded, reply); err != nil || len(reply.ProtoReflect().GetUnknown()) != 0 || reply.GetStatus() == "" {
		return nil, errors.New("invalid file reply")
	}
	return reply, nil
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

func serveCopyFileGrant(ctx context.Context, stream *mux.Stream, reference string, open *protocol.FileOpen, grant *protocol.FileCopyGrant, outcomes *temp.Manager, onBeginCopy, onReleaseCopy func()) {
	if grant == nil || outcomes == nil || !uuid.Canonical(reference) || !uuid.Canonical(grant.GetExecutionId()) || !uuid.Canonical(grant.GetControlId()) {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	if open == nil || stream.Type() != "file" || stream.Priority() != 2 ||
		(grant.GetReadPath() == "" && grant.GetWritePath() == "") ||
		(grant.GetReadPath() != "" && !filepath.IsAbs(grant.GetReadPath())) ||
		(grant.GetWritePath() != "" && !filepath.IsAbs(grant.GetWritePath())) {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	switch open.GetMode() {
	case "read":
		if onReleaseCopy != nil {
			onReleaseCopy()
		}
		if grant.GetReadPath() == "" || open.Size != nil || open.GetSha256() != "" || open.GetName() != "" || open.GetMediaType() != "" {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		file, size, digest, err := temp.OpenCopyRead(ctx, grant.GetReadPath())
		if err != nil {
			rejectCopyFile(stream, temp.CopyFailed)
			return
		}
		defer file.Close()
		if !ackFile(stream, &protocol.FileReply{Status: "READ", Size: &size, Sha256: digest}) {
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
		if grant.GetWritePath() == "" || open.Size == nil || *open.Size < 0 || *open.Size == math.MaxInt64 ||
			!validCopyDigest(open.GetSha256()) || open.GetName() != "" || open.GetMediaType() != "" {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		if ctx.Err() != nil {
			_ = stream.Reset(mux.Cancel)
			return
		}
		status, started := outcomes.BeginCopy(grant.GetExecutionId(), grant.GetControlId(), reference)
		if onBeginCopy != nil {
			onBeginCopy()
		}
		if !started {
			replyStoredCopyResult(stream, status)
			return
		}
		finished := false
		defer func() {
			if !finished {
				outcomes.FinishCopy(grant.GetExecutionId(), grant.GetControlId(), reference, temp.CopyFailed)
			}
		}()
		if !ackFile(stream, &protocol.FileReply{Status: "SEND"}) {
			outcomes.FinishCopy(grant.GetExecutionId(), grant.GetControlId(), reference, temp.CopyFailed)
			finished = true
			return
		}
		status = temp.PublishCopy(grant.GetWritePath(), &copyContextReader{ctx: ctx, reader: stream}, *open.Size, open.GetSha256(), func() bool {
			return ctx.Err() == nil && stream.Context().Err() == nil
		})
		outcomes.FinishCopy(grant.GetExecutionId(), grant.GetControlId(), reference, status)
		finished = true
		writeFileReply(stream, &protocol.FileReply{Status: status})
	default:
		_ = stream.Reset(mux.Unauthorized)
	}
}

func replyStoredCopyResult(stream *mux.Stream, status string) {
	if status == temp.CopyUnknown {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if ackFile(stream, &protocol.FileReply{Status: "RESULT"}) && awaitTempFileFIN(stream) {
		writeFileReply(stream, &protocol.FileReply{Status: status})
	}
}

func rejectCopyFile(stream *mux.Stream, status string) {
	if ackFile(stream, &protocol.FileReply{Status: "RESULT"}) && awaitTempFileFIN(stream) {
		writeFileReply(stream, &protocol.FileReply{Status: status})
	}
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

func validCopyDigest(value string) bool {
	decoded, err := hex.DecodeString(value)
	return err == nil && len(decoded) == sha256.Size && hex.EncodeToString(decoded) == value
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
	if digest := hex.EncodeToString(r.hash.Sum(nil)); digest != r.digest {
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
