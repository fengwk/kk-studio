package transport

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

type skillSyncFixture struct {
	t      *testing.T
	ctx    context.Context
	client *mux.Session
	skills string
}

// newSkillSyncFixture serves every incoming stream under grant, with the card's real directory.
func newSkillSyncFixture(t *testing.T, grant *protocol.FileStreamGrant) skillSyncFixture {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	t.Cleanup(cancel)
	left, right := net.Pipe()
	client, daemon := relayTestOuter(t, ctx, left, right)
	t.Cleanup(func() { _ = client.Close(); _ = daemon.Close() })
	card := t.TempDir()
	store, err := skillstore.Open(card)
	if err != nil {
		t.Fatal(err)
	}
	scope, err := proto.Marshal(grant)
	if err != nil {
		t.Fatal(err)
	}
	connection := &ControlConnection{skills: store}
	go func() {
		for {
			stream, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			go connection.ServeFilePeer(stream.Context(), stream, uuid.New(), 0, stream.Params(), scope)
		}
	}()
	return skillSyncFixture{t: t, ctx: ctx, client: client, skills: filepath.Join(card, "skills")}
}

func skillGrant() *protocol.FileStreamGrant {
	return &protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Skill{Skill: &protocol.FileSkillGrant{}}}
}

func (f skillSyncFixture) open(request *protocol.FileOpen) *mux.Stream {
	f.t.Helper()
	params, err := proto.Marshal(request)
	if err != nil {
		f.t.Fatal(err)
	}
	stream, err := f.client.OpenStream(f.ctx, "file", params, 2)
	if err != nil {
		f.t.Fatal(err)
	}
	return stream
}

// start waits for the lock and returns the stream with the reported inventory.
func (f skillSyncFixture) start() (*mux.Stream, *protocol.SkillInventory) {
	f.t.Helper()
	stream := f.open(&protocol.FileOpen{Mode: "skill-sync"})
	ack, err := stream.WaitOpen(f.ctx)
	if err != nil {
		f.t.Fatal(err)
	}
	if reply, err := decodeFileReply(ack); err != nil || reply.GetStatus() != "READY" {
		f.t.Fatalf("OPEN_ACK = %v, %v", reply, err)
	}
	return stream, f.inventory(stream)
}

func (f skillSyncFixture) inventory(stream *mux.Stream) *protocol.SkillInventory {
	f.t.Helper()
	inventory := new(protocol.SkillInventory)
	if err := readSkillMessage(stream, inventory); err != nil {
		f.t.Fatal(err)
	}
	return inventory
}

func (f skillSyncFixture) finish(stream *mux.Stream, plan *protocol.SkillSyncPlan, archives ...[]byte) *protocol.SkillInventory {
	f.t.Helper()
	if err := writeSkillMessage(stream, plan); err != nil {
		f.t.Fatal(err)
	}
	for _, archive := range archives {
		if _, err := stream.Write(archive); err != nil {
			f.t.Fatal(err)
		}
	}
	if err := stream.CloseWrite(); err != nil {
		f.t.Fatal(err)
	}
	result := f.inventory(stream)
	if rest, err := io.ReadAll(stream); err != nil || len(rest) != 0 {
		f.t.Fatalf("after the result: %q, %v; want FIN", rest, err)
	}
	return result
}

func skillArchive(t *testing.T, name string) (*protocol.SkillPackage, []byte) {
	t.Helper()
	var buffer bytes.Buffer
	writer := zip.NewWriter(&buffer)
	file, err := writer.Create("manifest.json")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := io.WriteString(file, `{"name":"`+name+`","description":"Package","skills":[{"name":"`+name+`","description":"Test","path":"skills/0/SKILL.md"}]}`); err != nil {
		t.Fatal(err)
	}
	file, err = writer.Create("skills/0/SKILL.md")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := io.WriteString(file, "---\nname: "+name+"\ndescription: Test\n---\n"); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256(buffer.Bytes())
	return &protocol.SkillPackage{Id: nextNumericTestID(), Sha256: hex.EncodeToString(digest[:]), Size: int64(buffer.Len()), Name: name}, buffer.Bytes()
}

func TestSkillSyncInstallsRetainsAndRemoves(t *testing.T) {
	f := newSkillSyncFixture(t, skillGrant())
	first, firstArchive := skillArchive(t, "first")
	second, secondArchive := skillArchive(t, "second")

	stream, before := f.start()
	if len(before.GetInstalled()) != 0 {
		t.Fatalf("empty Environment reported %v", before)
	}
	result := f.finish(stream, &protocol.SkillSyncPlan{Install: []*protocol.SkillPackage{first, second}}, firstArchive, secondArchive)
	if len(result.GetInstalled()) != 2 || result.GetFailedId() != 0 || result.GetErrorCode() != "" {
		t.Fatalf("install result = %v", result)
	}

	stream, before = f.start()
	if !proto.Equal(before, result) {
		t.Fatalf("inventory = %v, want %v", before, result)
	}
	result = f.finish(stream, &protocol.SkillSyncPlan{RetainIds: []int64{first.GetId()}})
	if len(result.GetInstalled()) != 1 || !proto.Equal(result.GetInstalled()[0], first) {
		t.Fatalf("retain result = %v, want only %v", result, first)
	}

	stream, _ = f.start()
	if result = f.finish(stream, &protocol.SkillSyncPlan{}); !proto.Equal(result, &protocol.SkillInventory{}) {
		t.Fatalf("clear result = %v, want empty", result)
	}
	if entries, err := os.ReadDir(f.skills); err != nil || len(entries) != 0 {
		t.Fatalf("skills directory = %v, %v; want empty", entries, err)
	}
}

// FIN instead of a plan only reads. A plan cut off at any byte is an error, not a read.
func TestSkillInventoryReadChangesNothing(t *testing.T) {
	f := newSkillSyncFixture(t, skillGrant())
	pkg, archive := skillArchive(t, "first")
	stream, _ := f.start()
	want := f.finish(stream, &protocol.SkillSyncPlan{Install: []*protocol.SkillPackage{pkg}}, archive)
	unmanaged := filepath.Join(f.skills, "unmanaged", "keep.txt")
	if err := os.MkdirAll(filepath.Dir(unmanaged), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(unmanaged, []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name string
		sent []byte
		read bool
	}{
		{"FIN", nil, true},
		{"truncated prefix", []byte{0, 0}, false},
		{"missing body", []byte{0, 0, 0, 5}, false},
		{"truncated body", []byte{0, 0, 0, 5, 0x0a}, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f.t = t
			stream, inventory := f.start()
			if !proto.Equal(inventory, want) {
				t.Fatalf("inventory = %v, want %v", inventory, want)
			}
			if len(tc.sent) != 0 {
				if _, err := stream.Write(tc.sent); err != nil {
					t.Fatal(err)
				}
			}
			if err := stream.CloseWrite(); err != nil {
				t.Fatal(err)
			}
			if rest, err := io.ReadAll(stream); len(rest) != 0 || (err == nil) != tc.read {
				t.Fatalf("after FIN: %q, %v; want clean end %v", rest, err, tc.read)
			}
			if body, err := os.ReadFile(unmanaged); err != nil || string(body) != "keep" {
				t.Fatalf("reading changed the skills directory: %q, %v", body, err)
			}
		})
	}
	// The read released the lock, and an explicit empty plan still deletes everything.
	f.t = t
	stream, _ = f.start()
	f.finish(stream, &protocol.SkillSyncPlan{})
	if entries, err := os.ReadDir(f.skills); err != nil || len(entries) != 0 {
		t.Fatalf("skills directory = %v, %v; want empty", entries, err)
	}
}

func TestSkillSyncReportsTheFailedPackage(t *testing.T) {
	f := newSkillSyncFixture(t, skillGrant())
	first, firstArchive := skillArchive(t, "first")
	broken, brokenArchive := skillArchive(t, "broken")
	broken.Name = "expected"
	skipped, skippedArchive := skillArchive(t, "skipped")
	stream, _ := f.start()
	result := f.finish(stream, &protocol.SkillSyncPlan{Install: []*protocol.SkillPackage{first, broken, skipped}}, firstArchive, brokenArchive, skippedArchive)
	if result.GetFailedId() != broken.GetId() || result.GetErrorCode() != skillstore.CodeNameMismatch {
		t.Fatalf("failure = %v", result)
	}
	if len(result.GetInstalled()) != 1 || !proto.Equal(result.GetInstalled()[0], first) {
		t.Fatalf("installed = %v, want only %v", result.GetInstalled(), first)
	}
}

func TestSkillSyncsAreSerialized(t *testing.T) {
	f := newSkillSyncFixture(t, skillGrant())
	pkg, archive := skillArchive(t, "first")
	stream, _ := f.start()
	waiting := f.open(&protocol.FileOpen{Mode: "skill-sync"})
	short, cancel := context.WithTimeout(f.ctx, 50*time.Millisecond)
	defer cancel()
	if _, err := waiting.WaitOpen(short); short.Err() == nil {
		t.Fatalf("second synchronization was admitted while the first held the lock: %v", err)
	}
	f.finish(stream, &protocol.SkillSyncPlan{Install: []*protocol.SkillPackage{pkg}}, archive)
	if _, err := waiting.WaitOpen(f.ctx); err != nil {
		t.Fatal(err)
	}
	if inventory := f.inventory(waiting); len(inventory.GetInstalled()) != 1 || !proto.Equal(inventory.GetInstalled()[0], pkg) {
		t.Fatalf("second inventory = %v, want the first result", inventory)
	}
}

// Bytes after the plan and its archives violate the protocol, which the reset code tells Studio.
func TestSkillSyncRejectsTrailingBytes(t *testing.T) {
	f := newSkillSyncFixture(t, skillGrant())
	stream, _ := f.start()
	if err := writeSkillMessage(stream, &protocol.SkillSyncPlan{}); err != nil {
		t.Fatal(err)
	}
	_, err := stream.Write([]byte{0})
	if err == nil {
		err = stream.CloseWrite()
	}
	requireSkillProtocolReset(t, stream, err)
}

// The peer can reject a bad frame before Write or CloseWrite returns.
// Whichever side observes it first, only a protocol reset is valid.
func requireSkillProtocolReset(t *testing.T, stream *mux.Stream, err error) {
	t.Helper()
	if err == nil {
		_, err = stream.Read(make([]byte, 1))
	}
	var reset *mux.Error
	if !errors.As(err, &reset) || reset.Code != mux.ProtocolError {
		t.Fatalf("skill synchronization ended with %v, want reset %d", err, mux.ProtocolError)
	}
}

// An interrupted stream releases the lock, installs nothing partial and keeps finished packages.
func TestSkillSyncInterruptedStream(t *testing.T) {
	f := newSkillSyncFixture(t, skillGrant())
	first, firstArchive := skillArchive(t, "first")
	partial, partialArchive := skillArchive(t, "partial")
	stream, _ := f.start()
	if err := writeSkillMessage(stream, &protocol.SkillSyncPlan{Install: []*protocol.SkillPackage{first, partial}}); err != nil {
		t.Fatal(err)
	}
	if _, err := stream.Write(append(bytes.Clone(firstArchive), partialArchive[:len(partialArchive)/2]...)); err != nil {
		t.Fatal(err)
	}
	for {
		if _, err := os.Stat(filepath.Join(f.skills, decimalReference(first.GetId()))); err == nil {
			break
		}
		select {
		case <-f.ctx.Done():
			t.Fatal("first skill was not installed")
		case <-time.After(5 * time.Millisecond):
		}
	}
	if err := stream.Reset(mux.Cancel); err != nil {
		t.Fatal(err)
	}
	_, inventory := f.start()
	if len(inventory.GetInstalled()) != 1 || !proto.Equal(inventory.GetInstalled()[0], first) {
		t.Fatalf("inventory after interruption = %v, want %v", inventory, first)
	}
	if entries, err := os.ReadDir(f.skills); err != nil || len(entries) != 1 {
		t.Fatalf("skills directory = %v, %v", entries, err)
	}
}

func TestSkillSyncRejectsInvalidPlans(t *testing.T) {
	valid, archive := skillArchive(t, "valid")
	change := func(edit func(*protocol.SkillPackage)) []*protocol.SkillPackage {
		pkg := proto.CloneOf(valid)
		edit(pkg)
		return []*protocol.SkillPackage{pkg}
	}
	for name, plan := range map[string]*protocol.SkillSyncPlan{
		"invalid retain":  {RetainIds: []int64{-1}},
		"invalid install": {Install: change(func(p *protocol.SkillPackage) { p.Id = -1 })},
		"digest":          {Install: change(func(p *protocol.SkillPackage) { p.Sha256 = strings.ToUpper(p.Sha256) + "0" })},
		"archive limit":   {Install: change(func(p *protocol.SkillPackage) { p.Size = skillstore.MaxArchiveBytes + 1 })},
		"no size":         {Install: change(func(p *protocol.SkillPackage) { p.Size = 0 })},
		"repeated skill":  {Install: []*protocol.SkillPackage{valid, valid}},
	} {
		t.Run(name, func(t *testing.T) {
			f := newSkillSyncFixture(t, skillGrant())
			stream, _ := f.start()
			f.finish(stream, &protocol.SkillSyncPlan{Install: []*protocol.SkillPackage{valid}}, archive)
			stream, _ = f.start()
			requireSkillProtocolReset(t, stream, writeSkillMessage(stream, plan))
			_, inventory := f.start()
			if len(inventory.GetInstalled()) != 1 {
				t.Fatalf("invalid plan changed the inventory: %v", inventory)
			}
		})
	}
	t.Run("message limit", func(t *testing.T) {
		f := newSkillSyncFixture(t, skillGrant())
		stream, _ := f.start()
		_, err := stream.Write([]byte{0, 0x40, 0, 1})
		requireSkillProtocolReset(t, stream, err)
	})
}

func TestSkillSyncAuthorization(t *testing.T) {
	size := int64(1)
	unknown := skillGrant()
	unknown.GetSkill().ProtoReflect().SetUnknown([]byte{0x0a, 0x01, 'x'})
	for name, tc := range map[string]struct {
		grant *protocol.FileStreamGrant
		open  *protocol.FileOpen
	}{
		"upload mode":      {skillGrant(), &protocol.FileOpen{Mode: "upload", Size: &size}},
		"read mode":        {skillGrant(), &protocol.FileOpen{Mode: "read"}},
		"name":             {skillGrant(), &protocol.FileOpen{Mode: "skill-sync", Name: "x"}},
		"media type":       {skillGrant(), &protocol.FileOpen{Mode: "skill-sync", MediaType: "x"}},
		"size":             {skillGrant(), &protocol.FileOpen{Mode: "skill-sync", Size: &size}},
		"digest":           {skillGrant(), &protocol.FileOpen{Mode: "skill-sync", Sha256: "x"}},
		"path in grant":    {unknown, &protocol.FileOpen{Mode: "skill-sync"}},
		"grant of a file":  {&protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Read{Read: &protocol.FileReadGrant{ManagedEntryId: uuid.New()}}}, &protocol.FileOpen{Mode: "skill-sync"}},
		"grant without it": {&protocol.FileStreamGrant{}, &protocol.FileOpen{Mode: "skill-sync"}},
	} {
		t.Run(name, func(t *testing.T) {
			f := newSkillSyncFixture(t, tc.grant)
			if ack, err := f.open(tc.open).WaitOpen(f.ctx); err == nil || f.ctx.Err() != nil {
				t.Fatalf("OPEN_ACK = %x, %v; want rejection", ack, err)
			}
			if _, err := os.Stat(f.skills); !os.IsNotExist(err) {
				t.Fatalf("rejected stream created the skills directory: %v", err)
			}
		})
	}
}
