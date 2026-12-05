package transport

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

// The same verified host publication is used for first report, status and
// replay; a failed report never exposes an entry ID as a browser receipt.
func TestTempFileStream(t *testing.T) {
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
	grant := tempFileGrant{cwd: t.TempDir(), operationID: uuid.New(), key: fmt.Sprintf("%x", sha256.Sum256([]byte("test scope")))}
	content := "original attachment bytes"
	size := int64(len(content))
	open := tempFileOpen{Mode: "upload", OperationID: grant.operationID, Name: "file.txt", Size: &size, SHA256: fmt.Sprintf("%x", sha256.Sum256([]byte(content))), MediaType: "text/plain"}
	const receiptID = "affeaffe-0000-4000-8000-000000000000"
	publications := make(chan temp.Receipt, 3)
	report := func(_ context.Context, publication temp.Receipt, name, media string) (string, error) {
		if name != open.Name || media != open.MediaType || publication.SHA256 != open.SHA256 || publication.Size != size {
			return "", errors.New("unexpected publication facts")
		}
		publications <- publication
		return receiptID, nil
	}
	exchange := func(g tempFileGrant, params tempFileOpen, reporter tempPublicationReporter, wantAck, body string) ([]byte, tempFileMessage) {
		t.Helper()
		payload, err := json.Marshal(params)
		if err != nil {
			t.Fatal(err)
		}
		stream, err := client.OpenStream(ctx, "file", payload, 2)
		if err != nil {
			t.Fatal(err)
		}
		defer stream.Close()
		server, err := daemon.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		go serveTempFile(ctx, server, manager, g, reporter)
		ack, err := stream.WaitOpen(ctx)
		var message tempFileMessage
		if err != nil || json.Unmarshal(ack, &message) != nil || message.Status != wantAck {
			t.Fatalf("ack = %s, %v; want %s", ack, err, wantAck)
		}
		if body != "" {
			if _, err := io.WriteString(stream, body); err != nil {
				t.Fatal(err)
			}
		}
		if err := stream.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		out, err := io.ReadAll(stream)
		if err != nil {
			t.Fatal(err)
		}
		return out, message
	}
	assertStatus := func(out []byte, status, id string) {
		t.Helper()
		var msg tempFileMessage
		if err := json.Unmarshal(out, &msg); err != nil || msg.Status != status || msg.ReceiptID != id {
			t.Fatalf("result = %s, want %s / %s", out, status, id)
		}
	}
	oversize := temp.Quota + 1
	tooBig := open
	tooBig.Size = &oversize
	exchange(grant, tooBig, report, "QUOTA_EXCEEDED", "")
	bad := open
	bad.SHA256 = fmt.Sprintf("%x", sha256.Sum256([]byte("wrong")))
	out, _ := exchange(grant, bad, report, "SEND", content)
	assertStatus(out, "DIGEST_MISMATCH", "")
	if _, _, _, err := manager.LookupUpload(grant.key); !errors.Is(err, temp.ErrNotPublished) {
		t.Fatalf("digest mismatch published: %v", err)
	}
	out, _ = exchange(grant, open, func(context.Context, temp.Receipt, string, string) (string, error) {
		return "", errors.New("Studio disconnected")
	}, "SEND", content)
	assertStatus(out, "REPORT_UNAVAILABLE", "")
	out, _ = exchange(grant, tempFileOpen{Mode: "status", OperationID: grant.operationID}, report, "RESULT", "")
	assertStatus(out, "COMPLETE", receiptID)
	out, _ = exchange(grant, open, report, "RESULT", "")
	assertStatus(out, "COMPLETE", receiptID)
	first, replay := <-publications, <-publications
	if first != replay {
		t.Fatalf("replay produced a different publication: %v / %v", first, replay)
	}
	out, ack := exchange(tempFileGrant{entryID: first.EntryID}, tempFileOpen{Mode: "read"}, nil, "READ", "")
	if string(out) != content || ack.Size == nil || *ack.Size != size || ack.SHA256 != open.SHA256 {
		t.Fatalf("read = %q, %+v", out, ack)
	}
}
