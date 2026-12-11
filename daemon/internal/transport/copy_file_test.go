package transport

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"google.golang.org/protobuf/proto"
)

func TestFileCopyUsesEndToEndOpenAndGrantAuthority(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	left, right := net.Pipe()
	client, daemon := relayTestOuter(t, ctx, left, right)
	defer client.Close()
	defer daemon.Close()
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	directory := t.TempDir()
	sourcePath := filepath.Join(directory, "source.bin")
	destinationPath := filepath.Join(directory, "destination.bin")
	content := []byte("verified copy bytes")
	digest := sha256.Sum256(content)
	if err := os.WriteFile(sourcePath, content, 0600); err != nil {
		t.Fatal(err)
	}
	grant := &protocol.FileCopyGrant{ExecutionId: execution, TurnId: turn, ReadPath: sourcePath, WritePath: destinationPath}
	fileServer := &ControlConnection{temporary: manager}
	var refs = make(chan string, 4)
	go func() {
		for {
			incoming, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			var envelope protocol.EndToEndOpen
			if err := proto.Unmarshal(incoming.Params(), &envelope); err != nil || envelope.GetReference() != operation {
				_ = incoming.Reset(mux.Unauthorized)
				continue
			}
			var open protocol.FileOpen
			if err := proto.Unmarshal(envelope.GetParams(), &open); err != nil {
				_ = incoming.Reset(mux.Unauthorized)
				continue
			}
			refs <- envelope.GetReference()
			fileGrant := &protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Copy{Copy: grant}}
			go fileServer.serveFileGrant(ctx, incoming, envelope.GetReference(), envelope.GetParams(), fileGrant)
		}
	}()
	status, err := UploadCopy(ctx, client, operation, bytesReader(content), int64(len(content)), hex.EncodeToString(digest[:]))
	if err != nil || status != temp.CopyComplete {
		t.Fatalf("UploadCopy = %q, %v", status, err)
	}
	reader, size, gotDigest, err := OpenCopyRead(ctx, client, operation)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	copied, err := io.ReadAll(reader)
	if err != nil || string(copied) != string(content) || size != int64(len(content)) || gotDigest != hex.EncodeToString(digest[:]) {
		t.Fatalf("OpenCopyRead = %q, %d, %s, %v", copied, size, gotDigest, err)
	}
	if got := manager.CopyStatus(execution, turn, operation); got != temp.CopyComplete {
		t.Fatalf("copy receipt = %q", got)
	}
	for range 2 {
		select {
		case ref := <-refs:
			if ref != operation {
				t.Fatalf("OPEN reference = %q, want %q", ref, operation)
			}
		case <-ctx.Done():
			t.Fatal("file OPEN not observed")
		}
	}
	actual, err := os.ReadFile(destinationPath)
	if err != nil || string(actual) != string(content) {
		t.Fatalf("destination = %q, %v", actual, err)
	}
}

func TestPublishLocalCopyUsesScopedReceipt(t *testing.T) {
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	connection := &ControlConnection{temporary: manager}
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	content := []byte("local publication")
	digest := sha256.Sum256(content)
	path := filepath.Join(t.TempDir(), "destination.bin")
	var authorized int
	publish := func(id string, destination string, data []byte) string {
		sum := sha256.Sum256(data)
		return connection.PublishLocalCopy(context.Background(), execution, turn, id, destination, bytesReader(data),
			int64(len(data)), hex.EncodeToString(sum[:]), func(context.Context) error {
				authorized++
				return nil
			})
	}
	if status := publish(operation, path, content); status != temp.CopyComplete {
		t.Fatalf("publication status = %q", status)
	}
	if status := publish(operation, filepath.Join(t.TempDir(), "ignored.bin"), []byte("different")); status != temp.CopyComplete {
		t.Fatalf("duplicate status = %q", status)
	}
	if got := manager.CopyStatus(execution, turn, operation); got != temp.CopyComplete {
		t.Fatalf("scoped receipt = %q", got)
	}
	if authorized != 1 {
		t.Fatalf("authorization calls = %d, want 1", authorized)
	}
	actual, err := os.ReadFile(path)
	if err != nil || string(actual) != string(content) {
		t.Fatalf("published bytes = %q, %v", actual, err)
	}
	badID := uuid.New()
	if status := connection.PublishLocalCopy(context.Background(), execution, turn, badID, filepath.Join(t.TempDir(), "bad.bin"),
		bytesReader(content), int64(len(content)+1), hex.EncodeToString(digest[:]), func(context.Context) error { return nil }); status != temp.CopySizeMismatch {
		t.Fatalf("size mismatch status = %q", status)
	}
}

func TestFileGrantRejectsMissingScope(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	left, right := net.Pipe()
	client, daemon := relayTestOuter(t, ctx, left, right)
	defer client.Close()
	defer daemon.Close()
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	open := &protocol.FileOpen{Mode: "read"}
	params, err := proto.Marshal(open)
	if err != nil {
		t.Fatal(err)
	}
	reference := uuid.New()
	outer, err := proto.Marshal(&protocol.EndToEndOpen{Reference: reference, Params: params})
	if err != nil {
		t.Fatal(err)
	}
	stream, err := client.OpenStream(ctx, "file", outer, 2)
	if err != nil {
		t.Fatal(err)
	}
	incoming, err := daemon.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	server := &ControlConnection{temporary: manager}
	grant := &protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Copy{Copy: &protocol.FileCopyGrant{
		ExecutionId: uuid.New(), TurnId: uuid.New(),
	}}}
	go server.serveFileGrant(ctx, incoming, reference, params, grant)
	if _, err := stream.WaitOpen(ctx); err == nil {
		t.Fatal("missing read path was admitted")
	}
}

func bytesReader(data []byte) io.Reader { return &byteReader{data: append([]byte(nil), data...)} }

type byteReader struct{ data []byte }

func (r *byteReader) Read(p []byte) (int, error) {
	if len(r.data) == 0 {
		return 0, io.EOF
	}
	n := copy(p, r.data)
	r.data = r.data[n:]
	return n, nil
}
