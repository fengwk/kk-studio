package transport

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

func TestCopyGrantScopeAndLocalPublish(t *testing.T) {
	grant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "output.bin")}
	if !grant.valid() {
		t.Fatal("valid upload scope rejected")
	}
	for _, tc := range []copyGrant{
		{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "upload"},
		{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: "not-an-id", Mode: "read", Path: grant.Path},
		{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "status", Path: grant.Path},
		{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "other", Path: grant.Path},
	} {
		if tc.valid() {
			t.Fatalf("invalid scope accepted: %+v", tc)
		}
	}
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	if status, started := manager.BeginCopy(grant.ExecutionID, grant.TurnID, grant.OperationID); status != temp.CopyPending || !started {
		t.Fatalf("first scoped upload = %q, %v", status, started)
	}
	if status, started := manager.BeginCopy(grant.ExecutionID, grant.TurnID, grant.OperationID); status != temp.CopyPending || started {
		t.Fatalf("duplicate scoped upload = %q, %v", status, started)
	}
	if status := manager.CopyStatus(grant.ExecutionID, grant.TurnID, uuid.New()); status != temp.CopyUnknown {
		t.Fatalf("different operation leaked scoped status: %q", status)
	}
	manager.FinishCopy(grant.ExecutionID, grant.TurnID, grant.OperationID, temp.CopyComplete)
	if status := manager.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID); status != temp.CopyComplete {
		t.Fatalf("terminal scoped result = %q", status)
	}

	dir := t.TempDir()
	path := filepath.Join(dir, "output.bin")
	content := []byte("verified copy bytes")
	digest := sha256.Sum256(content)
	if got := PublishLocalCopy(context.Background(), path, bytesReader(content), int64(len(content)), hex.EncodeToString(digest[:])); got != temp.CopyComplete {
		t.Fatalf("publish status = %q", got)
	}
	if got := PublishLocalCopy(context.Background(), path, bytesReader([]byte("replacement")), int64(len("replacement")), hex.EncodeToString(sha256Bytes([]byte("replacement")))); got != temp.CopyDestinationExists {
		t.Fatalf("existing destination status = %q", got)
	}
	actual, err := os.ReadFile(path)
	if err != nil || string(actual) != string(content) {
		t.Fatalf("existing destination changed: %q, %v", actual, err)
	}
	if got := PublishLocalCopy(context.Background(), filepath.Join(dir, "size.bin"), bytesReader(content), int64(len(content)+1), hex.EncodeToString(digest[:])); got != temp.CopySizeMismatch {
		t.Fatalf("size mismatch status = %q", got)
	}
	if got := PublishLocalCopy(context.Background(), filepath.Join(dir, "digest.bin"), bytesReader(content), int64(len(content)), hex.EncodeToString(sha256Bytes([]byte("wrong")))); got != temp.CopyDigestMismatch {
		t.Fatalf("digest mismatch status = %q", got)
	}
	if _, err := os.Stat(path + ".part"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("staging file remains: %v", err)
	}
}

func TestCopyUploadLostReceiptIsReconciledByQuery(t *testing.T) {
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
	path := filepath.Join(t.TempDir(), "destination.bin")
	grant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: path}
	content := []byte("receipt is intentionally lost")
	digest := sha256.Sum256(content)

	statusGrant := &copyGrant{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "status"}
	readGrant := &copyGrant{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "read", Path: path}
	apiUploadContent := []byte("upload helper round trip")
	apiUploadDigest := sha256.Sum256(apiUploadContent)
	apiUploadGrant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "api-upload.bin")}
	var writeOpens, statusOpens atomic.Int32
	go func() {
		for {
			incoming, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			var request copyFileOpen
			if decodeCopyOpen(incoming.Params(), &request) {
				if request.OperationID == grant.OperationID {
					switch request.Mode {
					case "upload":
						writeOpens.Add(1)
					case "status":
						statusOpens.Add(1)
					}
				}
				if request.OperationID == apiUploadGrant.OperationID {
					go serveCopyFile(ctx, incoming, apiUploadGrant, manager)
					continue
				}
				switch request.Mode {
				case "status":
					go serveCopyFile(ctx, incoming, statusGrant, manager)
				case "read":
					go serveCopyFile(ctx, incoming, readGrant, manager)
				default:
					go serveCopyFile(ctx, incoming, grant, manager)
				}
			} else {
				_ = incoming.Reset(mux.Unauthorized)
			}
		}
	}()

	apiStatus, err := UploadCopy(ctx, client, apiUploadGrant.OperationID, bytesReader(apiUploadContent), int64(len(apiUploadContent)), hex.EncodeToString(apiUploadDigest[:]))
	if err != nil || apiStatus != temp.CopyComplete {
		t.Fatalf("UploadCopy status = %q, %v", apiStatus, err)
	}

	params, err := json.Marshal(copyFileOpen{Mode: "upload", OperationID: grant.OperationID, Size: int64Pointer(int64(len(content))), SHA256: hex.EncodeToString(digest[:])})
	if err != nil {
		t.Fatal(err)
	}
	stream, err := client.OpenStream(ctx, "file", params, 2)
	if err != nil {
		t.Fatal(err)
	}
	ack, err := stream.WaitOpen(ctx)
	message, decodeErr := decodeCopyMessage(ack)
	if err != nil || decodeErr != nil || message.Status != "SEND" {
		t.Fatalf("upload ack = %s, %v, %v", ack, err, decodeErr)
	}
	if _, err := stream.Write(content); err != nil {
		t.Fatal(err)
	}
	if err := stream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	for {
		status := manager.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID)
		if status != temp.CopyUnknown && status != temp.CopyPending {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal("upload outcome was not recorded")
		case <-time.After(time.Millisecond):
		}
	}
	_ = stream.Reset(mux.Cancel) // Simulate loss after durable terminal result and before receipt delivery.

	status, err := QueryCopy(ctx, client, grant.OperationID)
	if err != nil || status != temp.CopyComplete {
		t.Fatalf("query status = %q, %v", status, err)
	}
	if got := writeOpens.Load(); got != 1 {
		t.Fatalf("write OPEN count after receipt loss = %d, want 1", got)
	}
	if got := statusOpens.Load(); got != 1 {
		t.Fatalf("status-only OPEN count after receipt loss = %d, want 1", got)
	}
	actual, err := os.ReadFile(path)
	if err != nil || string(actual) != string(content) {
		t.Fatalf("published bytes = %q, %v", actual, err)
	}
	reader, size, readDigest, err := OpenCopyRead(ctx, client, grant.OperationID)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	copyBytes, err := io.ReadAll(reader)
	if err != nil || string(copyBytes) != string(content) || size != int64(len(content)) || readDigest != hex.EncodeToString(digest[:]) {
		t.Fatalf("copy read = %q / %d / %s, %v", copyBytes, size, readDigest, err)
	}
}

func int64Pointer(value int64) *int64 { return &value }

func sha256Bytes(value []byte) []byte {
	digest := sha256.Sum256(value)
	return digest[:]
}

type byteReader struct{ data []byte }

func bytesReader(data []byte) io.Reader { return &byteReader{data: append([]byte(nil), data...)} }

func (r *byteReader) Read(p []byte) (int, error) {
	if len(r.data) == 0 {
		return 0, io.EOF
	}
	n := copy(p, r.data)
	r.data = r.data[n:]
	return n, nil
}
