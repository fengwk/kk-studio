package ide

import (
	"context"
	"os"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestRecoveryActorAndVersion(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	backup := durableBackup(cfg, expiryTestViewID, "private")
	backup.ActorID = 7
	save := func() {
		t.Helper()
		if _, err := WriteRecoveryBackup(cfg, backup, defaultRecoveryQuota); err != nil {
			t.Fatal(err)
		}
	}
	save()
	s := &Service{cfg: cfg, recoveryQuota: defaultRecoveryQuota}
	call := func(actor int64, q *protocol.IdeRecoveryRequest, ok bool) *protocol.IdeRecoveryResponse {
		t.Helper()
		result, err := s.recovery(context.Background(), actor, q)
		if (err == nil) != ok {
			t.Fatalf("unexpected recovery outcome: %v", err)
		}
		return result.GetRecovery()
	}
	list := &protocol.IdeRecoveryRequest{}
	call(0, list, false)
	s.cfg.EnvironmentID = 88
	if len(call(7, list, true).Entries) != 0 {
		t.Fatal("foreign environment metadata")
	}
	s.cfg = cfg
	if len(call(8, list, true).Entries) != 0 {
		t.Fatal("foreign metadata")
	}
	e := call(7, list, true).Entries[0]
	request := &protocol.IdeRecoveryRequest{Key: e.Key, Version: e.Version}
	call(8, request, false)
	if string(call(7, request, true).Content) != "private" {
		t.Fatal("wrong content")
	}
	request.Delete = true
	call(8, request, false)
	save()
	call(7, request, false)
	request.Version = call(7, list, true).Entries[0].Version
	call(7, request, true)
	if len(call(7, list, true).Entries) != 0 {
		t.Fatal("not removed")
	}
	backup.Documents[0].Text = strings.Repeat("a", 256<<10) + "尾"
	save()
	path, err := recoveryPath(cfg, backup.ViewID)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path, recoveryPriorPath(path)); err != nil {
		t.Fatal(err)
	}
	// A corrupt replacement must not hide the retained usable rollback copy.
	if err := os.WriteFile(path, []byte("{"), 0600); err != nil {
		t.Fatal(err)
	}
	prior := call(7, list, true).Entries[0]
	read := &protocol.IdeRecoveryRequest{Key: prior.Key, Version: prior.Version}
	part := call(7, read, true)
	if !part.More || len(part.Content) != 256<<10 {
		t.Fatal("unbounded chunk")
	}
	read.Offset = int32(len(part.Content))
	if last := call(7, read, true); last.More || string(last.Content) != "尾" {
		t.Fatal("prior tail lost")
	}
}

func TestRecoveryAfterLeaseExpiry(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("requires durable recovery")
	}
	f := newExpiryFixture(t)
	root := t.TempDir()
	open := openCommandForTest(root, expiryTestViewID, expiryTestClaimID)
	open.ActorId = int64Ptr(7)
	ctx := context.Background()
	opened := f.service.HandleCommand(ctx, open)
	if !opened.GetOk() {
		t.Fatal(opened.GetCode())
	}
	f.host(opened, root, dirtySnapshot(root))
	f.clock.Advance(viewLeaseDuration)
	f.requireReclaimed(opened.GetViewId())
	list := &protocol.IdeCommand{Action: protocol.IdeAction_RECOVERY, ActorId: int64Ptr(7), Recovery: &protocol.IdeRecoveryRequest{}}
	wire := func(frame *protocol.Envelope) *protocol.Envelope {
		t.Helper()
		data, err := protocol.MarshalEnvelope(frame)
		if err != nil {
			t.Fatal(err)
		}
		decoded, err := protocol.UnmarshalEnvelope(data)
		if err != nil {
			t.Fatal(err)
		}
		return decoded
	}
	frame := &protocol.Envelope{EnvironmentId: int64Ptr(1), InvocationId: proto.String(expiryTestClaimID)}
	call := func(command *protocol.IdeCommand) *protocol.IdeResult {
		t.Helper()
		frame.MessageType = protocol.MessageType_IDE_COMMAND
		frame.Payload = &protocol.Envelope_IdeCommand{IdeCommand: command}
		result := f.service.HandleCommand(ctx, wire(frame).GetIdeCommand())
		frame.MessageType = protocol.MessageType_IDE_RESULT
		frame.Payload = &protocol.Envelope_IdeResult{IdeResult: result}
		return wire(frame).GetIdeResult()
	}
	result := call(list)
	if !result.GetOk() || len(result.GetRecovery().GetEntries()) != 1 {
		t.Fatal("missing expired view backup")
	}
	reuse := openCommandForTest(root, expiryTestViewID, expiryTestClaim2ID)
	reuse.ActorId = int64Ptr(8)
	if f.service.HandleCommand(ctx, reuse).GetOk() {
		t.Fatal("allowed another actor to replace a backup through view reuse")
	}
	entry := result.GetRecovery().GetEntries()[0]
	query := &protocol.IdeRecoveryRequest{Key: entry.Key, Version: entry.Version}
	command := &protocol.IdeCommand{Action: protocol.IdeAction_RECOVERY, Recovery: query}
	frame.MessageType = protocol.MessageType_IDE_COMMAND
	frame.Payload = &protocol.Envelope_IdeCommand{IdeCommand: command}
	if err := protocol.ValidateEnvelope(frame); err == nil {
		t.Fatal("missing actor accepted")
	}
	command.ActorId = int64Ptr(8)
	for _, remove := range []bool{false, true} {
		query.Delete = remove
		if denied := call(command); denied.GetOk() || denied.GetRecovery() != nil {
			t.Fatal("foreign actor authorized")
		}
	}
	command.ActorId = int64Ptr(7)
	query.Delete = false
	if read := call(command); !read.GetOk() || string(read.GetRecovery().GetContent()) != "unsaved" {
		t.Fatal("draft not readable after expiry")
	}
	query.Delete = true
	if removed := call(command); !removed.GetOk() || removed.GetRecovery() == nil {
		t.Fatal("cleanup not acknowledged")
	}
	if call(command).GetOk() {
		t.Fatal("deleted version still usable")
	}
	if page := call(list); !page.GetOk() || page.GetRecovery() == nil || len(page.GetRecovery().Entries) != 0 {
		t.Fatal("expected empty recovery page after cleanup")
	}
}
