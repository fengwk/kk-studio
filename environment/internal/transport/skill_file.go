package transport

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"log/slog"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const maxSkillMessageBytes = 4 << 20

func validSkillOpen(open *protocol.FileOpen) bool {
	return open.GetMode() == "skill-sync" && open.Size == nil && open.GetName() == "" && open.GetMediaType() == "" && open.GetSha256() == ""
}

func serveSkillSync(ctx context.Context, stream *mux.Stream, store *skillstore.Store) {
	inventory, code, ok := syncSkills(ctx, stream, store)
	if !ok {
		_ = stream.Reset(code)
		return
	}
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	if inventory != nil && writeSkillMessage(stream, inventory) != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	_ = stream.CloseWrite()
}

// syncSkills holds the Environment's skill lock. It returns the final inventory, or none when
// Studio only read the first one. When ok is false, code resets a stream which broke off or
// violated the protocol.
func syncSkills(ctx context.Context, stream *mux.Stream, store *skillstore.Store) (result *protocol.SkillInventory, code mux.Code, ok bool) {
	release, err := store.Lock(ctx)
	if err != nil {
		return nil, mux.Cancel, false
	}
	defer release()
	ctx, cancel := context.WithTimeout(ctx, copyOperationTimeout)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()

	installed, err := store.Installed()
	if err != nil {
		slog.Error("installed skills could not be read", "error", err)
		return nil, mux.InternalError, false
	}
	if !ackFile(stream, &protocol.FileReply{Status: "READY"}) || writeSkillMessage(stream, &protocol.SkillInventory{Installed: installed}) != nil {
		return nil, mux.InternalError, false
	}
	plan, err := readSkillPlan(stream)
	if err == io.EOF {
		return nil, 0, true
	}
	if err != nil {
		return nil, mux.ProtocolError, false
	}

	result = new(protocol.SkillInventory)
	if failedID, err := store.Retain(retainedSkills(installed, plan)); err != nil {
		slog.Warn("skill could not be removed", "skillId", failedID, "error", err)
		result.FailedId, result.ErrorCode = failedID, skillstore.CodeRemoveFailed
	}
	for index, pkg := range plan.GetInstall() {
		archive := make([]byte, pkg.GetSize())
		if _, err := io.ReadFull(stream, archive); err != nil {
			return nil, mux.Cancel, false
		}
		err := store.Install(ctx, pkg, archive)
		if ctx.Err() != nil {
			return nil, mux.Cancel, false
		}
		if err != nil {
			slog.Warn("skill could not be installed", "skillId", pkg.GetId(), "error", err)
			result.FailedId, result.ErrorCode = pkg.GetId(), skillstore.Code(err)
			// Studio may still be writing. Consume the rest so it can reach the reply.
			for _, skipped := range plan.GetInstall()[index+1:] {
				if _, err := io.CopyN(io.Discard, stream, skipped.GetSize()); err != nil {
					return nil, mux.Cancel, false
				}
			}
			break
		}
	}
	var extra [1]byte
	switch _, err := io.ReadFull(stream, extra[:]); err {
	case io.EOF:
	case nil:
		return nil, mux.ProtocolError, false
	default:
		return nil, mux.Cancel, false
	}
	if result.Installed, err = store.Installed(); err != nil {
		slog.Error("installed skills could not be read", "error", err)
		return nil, mux.InternalError, false
	}
	return result, 0, true
}

// retainedSkills keeps the complete installations Studio allows, and the previous versions of the
// skills about to be replaced.
func retainedSkills(installed []*protocol.SkillPackage, plan *protocol.SkillSyncPlan) map[string]struct{} {
	complete := make(map[string]struct{}, len(installed))
	for _, pkg := range installed {
		complete[pkg.GetId()] = struct{}{}
	}
	keep := make(map[string]struct{})
	for _, id := range plan.GetRetainIds() {
		if _, ok := complete[id]; ok {
			keep[id] = struct{}{}
		}
	}
	for _, pkg := range plan.GetInstall() {
		keep[pkg.GetId()] = struct{}{}
	}
	return keep
}

func readSkillPlan(stream io.Reader) (*protocol.SkillSyncPlan, error) {
	plan := new(protocol.SkillSyncPlan)
	if err := readSkillMessage(stream, plan); err != nil {
		return nil, err
	}
	invalid := errors.New("invalid skill synchronization plan")
	for _, id := range plan.GetRetainIds() {
		if !uuid.Canonical(id) {
			return nil, invalid
		}
	}
	seen := make(map[string]struct{}, len(plan.GetInstall()))
	for _, pkg := range plan.GetInstall() {
		if _, duplicate := seen[pkg.GetId()]; duplicate || !skillstore.ValidPackage(pkg) || len(pkg.ProtoReflect().GetUnknown()) != 0 {
			return nil, invalid
		}
		seen[pkg.GetId()] = struct{}{}
	}
	return plan, nil
}

// An inventory without skills and a plan that keeps nothing encode to zero bytes, so unlike
// mux.WriteMessage these messages may have length 0.
func writeSkillMessage(stream io.Writer, message proto.Message) error {
	encoded, err := proto.Marshal(message)
	if err != nil {
		return err
	}
	if len(encoded) == 0 {
		_, err := stream.Write(make([]byte, 4))
		return err
	}
	return mux.WriteMessage(stream, encoded, maxSkillMessageBytes)
}

// readSkillMessage returns io.EOF only for a FIN before the first byte of a message.
func readSkillMessage(stream io.Reader, message proto.Message) error {
	var prefix [4]byte
	if _, err := io.ReadFull(stream, prefix[:]); err != nil {
		return err
	}
	length := binary.BigEndian.Uint32(prefix[:])
	if length > maxSkillMessageBytes {
		return errors.New("skill message is too large")
	}
	encoded := make([]byte, length)
	if _, err := io.ReadFull(stream, encoded); err != nil {
		if err == io.EOF {
			err = io.ErrUnexpectedEOF
		}
		return err
	}
	if err := proto.Unmarshal(encoded, message); err != nil {
		return err
	}
	if len(message.ProtoReflect().GetUnknown()) != 0 {
		return errors.New("skill message has unknown fields")
	}
	return nil
}
