package transport

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

// RecordFilePeerAdmission preserves receipt evidence for copy destinations.
func RecordFilePeerAdmission(manager *temp.Manager) func(string, []byte) bool {
	return func(reference string, scope []byte) bool {
		var grant protocol.FileStreamGrant
		if manager == nil || proto.Unmarshal(scope, &grant) != nil || len(grant.ProtoReflect().GetUnknown()) != 0 {
			return true
		}
		copyGrant := grant.GetCopy()
		return copyGrant.GetWritePath() == "" || manager.MarkCopyAdmitted(copyGrant.GetExecutionId(), copyGrant.GetTurnId(), reference)
	}
}

// ServeFilePeer decodes an admitted file grant and serves its operation.
func (c *ControlConnection) ServeFilePeer(ctx context.Context, stream *mux.Stream, reference string, _ uint64, params, scope []byte) {
	var grant protocol.FileStreamGrant
	if proto.Unmarshal(scope, &grant) != nil {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	releaseCopy := func() {}
	if c.temporary != nil && len(grant.ProtoReflect().GetUnknown()) == 0 {
		if copyGrant := grant.GetCopy(); copyGrant != nil && copyGrant.GetWritePath() != "" {
			execID, turnID := copyGrant.GetExecutionId(), copyGrant.GetTurnId()
			var once sync.Once
			releaseCopy = func() {
				once.Do(func() {
					c.temporary.ReleaseCopyAdmitted(execID, turnID, reference)
				})
			}
		}
	}
	consumedCopy := false
	defer func() {
		if !consumedCopy {
			releaseCopy()
		}
	}()
	c.serveFileGrantWithCopyHooks(ctx, stream, reference, params, &grant, func() {
		consumedCopy = true
	}, releaseCopy)
}

// serveFileGrant executes a file stream using the already-admitted grant as its authority.
// OPEN params describe only the requested file operation; they never supply a path or key.
func (c *ControlConnection) serveFileGrant(ctx context.Context, stream *mux.Stream, reference string, params []byte, grant *protocol.FileStreamGrant) {
	c.serveFileGrantWithCopyHooks(ctx, stream, reference, params, grant, nil, nil)
}

func (c *ControlConnection) serveFileGrantWithCopyHooks(ctx context.Context, stream *mux.Stream, reference string, params []byte, grant *protocol.FileStreamGrant, onBeginCopy, onReleaseCopy func()) {
	if !uuid.Canonical(reference) || len(params) == 0 || len(params) > 2048 {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	open := new(protocol.FileOpen)
	if err := (proto.UnmarshalOptions{DiscardUnknown: false}).Unmarshal(params, open); err != nil || len(open.ProtoReflect().GetUnknown()) != 0 {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	if stream.Type() != "file" || stream.Priority() != 2 {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if skill := grant.GetSkill(); skill != nil {
		if c.skills == nil || len(grant.ProtoReflect().GetUnknown()) != 0 || len(skill.ProtoReflect().GetUnknown()) != 0 || !validSkillOpen(open) {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		serveSkillSync(ctx, stream, c.skills)
		return
	}
	if c.temporary == nil {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	if upload := grant.GetUpload(); upload != nil {
		if grant.GetRead() != nil || grant.GetCopy() != nil || !filepath.IsAbs(upload.GetCwd()) || !validCopyDigest(upload.GetOperationKey()) {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		if open.Mode != "upload" && open.Mode != "status" {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		if !validTempFileOpen(open) {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		report := func(ctx context.Context, receipt temp.Receipt, name, media string) (string, error) {
			return c.reportTempPublication(ctx, &protocol.TempPublication{
				RequestId: uuid.New(), OperationId: reference, ManagedEntryId: receipt.EntryID,
				Filename: name, MediaType: media, SizeBytes: &receipt.Size, Sha256: receipt.SHA256,
				RelativePath: receipt.RelativePath, ExpiresAtMs: receipt.ExpiresAt.UnixMilli(),
			})
		}
		serveTempFileGrant(ctx, stream, c.temporary, tempFileGrant{cwd: upload.GetCwd(), operationID: reference, key: upload.GetOperationKey()}, report, open)
		return
	}
	if read := grant.GetRead(); read != nil {
		if grant.GetCopy() != nil || !uuid.Canonical(read.GetManagedEntryId()) || open.Mode != "read" || !validTempFileOpen(open) {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		serveTempFileGrant(ctx, stream, c.temporary, tempFileGrant{entryID: read.GetManagedEntryId()}, nil, open)
		return
	}
	if copyGrant := grant.GetCopy(); copyGrant != nil {
		if copyGrant.GetExecutionId() == "" || copyGrant.GetTurnId() == "" ||
			!uuid.Canonical(copyGrant.GetExecutionId()) || !uuid.Canonical(copyGrant.GetTurnId()) {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		serveCopyFileGrant(ctx, stream, reference, open, copyGrant, c.temporary, onBeginCopy, onReleaseCopy)
		return
	}
	_ = stream.Reset(mux.Unauthorized)
}

// tempFileGrant is derived exclusively from the applicable FileStreamGrant.
type tempFileGrant struct {
	cwd, operationID, key string
	entryID               string
}

type tempPublicationReporter func(context.Context, temp.Receipt, string, string) (string, error)

func validTempFileOpen(open *protocol.FileOpen) bool {
	if open == nil {
		return false
	}
	switch open.Mode {
	case "upload":
		return open.Size != nil
	case "status", "read":
		return open.Size == nil && open.GetName() == "" && open.GetMediaType() == "" && open.GetSha256() == ""
	default:
		return false
	}
}

func serveTempFileGrant(ctx context.Context, stream *mux.Stream, manager *temp.Manager, grant tempFileGrant, report tempPublicationReporter, open *protocol.FileOpen) {
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	if open.Mode == "read" && grant.entryID != "" {
		if serveTempRead(stream, manager, grant.entryID) {
			awaitTempFileFIN(stream)
		}
		return
	}
	if (open.Mode != "upload" && open.Mode != "status") || grant.entryID != "" ||
		grant.key == "" || report == nil || !uuid.Canonical(grant.operationID) {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	var receipt temp.Receipt
	var err error
	name, media := open.GetName(), open.GetMediaType()
	if open.Mode == "status" {
		receipt, name, media, err = manager.LookupUpload(grant.key)
	} else {
		upload := temp.Upload{Key: grant.key, MediaType: media, Size: open.GetSize(), SHA256: open.GetSha256()}
		writer, existing, reserveErr := manager.ReserveUpload(grant.cwd, name, upload)
		if writer != nil {
			defer writer.Close()
			if !ackFile(stream, &protocol.FileReply{Status: "SEND"}) {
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
	if ackFile(stream, &protocol.FileReply{Status: "RESULT"}) && awaitTempFileFIN(stream) {
		finishTempFile(ctx, stream, manager, report, receipt, name, media, nil)
	}
}

func stageTempFile(stream io.Reader, writer *temp.Writer, upload temp.Upload) (temp.Receipt, error) {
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
	_, _ = hex.Decode(digest[:], []byte(upload.SHA256))
	return writer.Publish(upload.Size, digest)
}

func serveTempRead(stream *mux.Stream, manager *temp.Manager, entryID string) bool {
	file, receipt, release, err := manager.OpenRead(entryID)
	if err != nil {
		if errors.Is(err, temp.ErrNotPublished) {
			err = temp.ErrRemoved
		}
		rejectTempFile(stream, err)
		return false
	}
	defer release()
	defer file.Close()
	if !ackFile(stream, &protocol.FileReply{Status: "READ", Size: &receipt.Size, Sha256: receipt.SHA256}) {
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
	message := &protocol.FileReply{Status: tempFileStatus(err)}
	if err == nil {
		receipt.RelativePath = filepath.ToSlash(receipt.RelativePath)
		if id, reportErr := report(ctx, receipt, name, media); reportErr == nil && uuid.Canonical(id) {
			message = &protocol.FileReply{Status: "COMPLETE", ReceiptId: id}
		} else {
			message.Status = "REPORT_UNAVAILABLE"
		}
	}
	writeFileReply(stream, message)
}

func rejectTempFile(stream *mux.Stream, err error) {
	if ackFile(stream, &protocol.FileReply{Status: tempFileStatus(err)}) {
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

func ackFile(stream *mux.Stream, reply *protocol.FileReply) bool {
	encoded, err := proto.Marshal(reply)
	return err == nil && stream.Accept(encoded) == nil
}

func writeFileReply(stream *mux.Stream, reply *protocol.FileReply) {
	encoded, err := proto.Marshal(reply)
	if err != nil || mux.WriteMessage(stream, encoded, 2048) != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	_ = stream.CloseWrite()
}

func readFileReply(stream io.Reader) (*protocol.FileReply, error) {
	encoded, err := mux.ReadMessage(stream, 2048)
	if err != nil {
		return nil, err
	}
	reply := new(protocol.FileReply)
	if err := proto.Unmarshal(encoded, reply); err != nil || len(reply.ProtoReflect().GetUnknown()) != 0 || reply.GetStatus() == "" {
		return nil, errors.New("invalid file reply")
	}
	return reply, nil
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
