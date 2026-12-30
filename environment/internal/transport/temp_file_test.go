package transport

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

func TestFileReplyValidation(t *testing.T) {
	encode := func(reply *protocol.FileReply) []byte {
		body, err := proto.Marshal(reply)
		if err != nil {
			t.Fatal(err)
		}
		return body
	}
	readBody := func(body []byte) (*protocol.FileReply, error) {
		var wire bytes.Buffer
		if err := mux.WriteMessage(&wire, body, len(body)); err != nil {
			t.Fatal(err)
		}
		return readFileReply(&wire)
	}
	valid := &protocol.FileReply{Status: "COMPLETE", ReceiptId: proto.Int64(1)}
	for name, decode := range map[string]func([]byte) (*protocol.FileReply, error){"ACK": decodeFileReply, "body": readBody} {
		t.Run(name, func(t *testing.T) {
			if got, err := decode(encode(valid)); err != nil || !proto.Equal(got, valid) {
				t.Fatalf("valid reply = %v, %v", got, err)
			}
			for kind, data := range map[string][]byte{
				"missing status": encode(&protocol.FileReply{ReceiptId: valid.ReceiptId}),
				"unknown field":  append(encode(valid), 0xf8, 0x07, 1),
				"truncated":      append(encode(valid), 0x80),
			} {
				if _, err := decode(data); err == nil {
					t.Errorf("accepted %s", kind)
				}
			}
		})
	}
	for _, size := range []int{2048, 2049} {
		body := encode(&protocol.FileReply{Status: strings.Repeat("x", size-3)})
		if _, err := readBody(body); len(body) != size || (err == nil) != (size == 2048) {
			t.Fatalf("body size %d: %v", len(body), err)
		}
	}
}

func TestTempFileProtobufStream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	left, right := net.Pipe()
	client, daemon := relayTestOuter(t, ctx, left, right)
	defer client.Close()
	defer daemon.Close()
	manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	key := sha256.Sum256([]byte("operation-key"))
	grant := tempFileGrant{cwd: t.TempDir(), operationID: uuid.New(), key: hex.EncodeToString(key[:])}
	content := []byte("original attachment bytes")
	digest := sha256.Sum256(content)
	size := int64(len(content))
	open := &protocol.FileOpen{Mode: "upload", Name: "file.txt", Size: &size, Sha256: hex.EncodeToString(digest[:]), MediaType: "text/plain"}
	const receiptID int64 = 9007199254740993
	var published temp.Receipt
	report := func(_ context.Context, receipt temp.Receipt, name, media string) (int64, error) {
		if name != open.Name || media != open.MediaType || receipt.SHA256 != open.Sha256 || receipt.Size != size {
			return 0, errors.New("unexpected publication facts")
		}
		published = receipt
		return receiptID, nil
	}
	exchange := func(g tempFileGrant, request *protocol.FileOpen, reporter tempPublicationReporter, body []byte, wantAck string) (*protocol.FileReply, []byte) {
		t.Helper()
		params, err := proto.Marshal(request)
		if err != nil {
			t.Fatal(err)
		}
		stream, err := client.OpenStream(ctx, "file", params, 2)
		if err != nil {
			t.Fatal(err)
		}
		defer stream.Close()
		server, err := daemon.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		go serveTempFileGrant(ctx, server, manager, g, reporter, request)
		ackBytes, err := stream.WaitOpen(ctx)
		ack, decodeErr := decodeFileReply(ackBytes)
		if err != nil || decodeErr != nil || ack.Status != wantAck {
			t.Fatalf("OPEN_ACK = %v, %v, %v; want %s", ack, err, decodeErr, wantAck)
		}
		if len(body) != 0 {
			if _, err := stream.Write(body); err != nil {
				t.Fatal(err)
			}
		}
		if err := stream.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		if wantAck == "READ" {
			out, err := io.ReadAll(stream)
			if err != nil {
				t.Fatal(err)
			}
			return ack, out
		}
		if wantAck != "SEND" && wantAck != "RESULT" {
			out, err := io.ReadAll(stream)
			if err != nil || len(out) != 0 {
				t.Fatalf("rejection response body = %q, %v", out, err)
			}
			return ack, nil
		}
		result, err := readFileReply(stream)
		if err != nil {
			t.Fatal(err)
		}
		return result, nil
	}
	oversize := temp.Quota + 1
	tooBig := &protocol.FileOpen{Mode: "upload", Name: open.Name, Size: &oversize, Sha256: open.Sha256, MediaType: open.MediaType}
	if got, _ := exchange(grant, tooBig, report, nil, "QUOTA_EXCEEDED"); got.Status != "QUOTA_EXCEEDED" {
		t.Fatalf("oversize upload result = %s", got.Status)
	}
	bad := proto.Clone(open).(*protocol.FileOpen)
	wrongDigest := sha256.Sum256([]byte("wrong"))
	bad.Sha256 = hex.EncodeToString(wrongDigest[:])
	if got, _ := exchange(grant, bad, report, content, "SEND"); got.Status != "DIGEST_MISMATCH" {
		t.Fatalf("bad digest result = %s", got.Status)
	}
	if _, _, _, err := manager.LookupUpload(grant.key); !errors.Is(err, temp.ErrNotPublished) {
		t.Fatalf("digest mismatch published: %v", err)
	}
	if got, _ := exchange(grant, open, func(context.Context, temp.Receipt, string, string) (int64, error) {
		return 0, errors.New("Studio disconnected")
	}, content, "SEND"); got.Status != "REPORT_UNAVAILABLE" {
		t.Fatalf("failed report result = %s", got.Status)
	}
	status := &protocol.FileOpen{Mode: "status"}
	if got, _ := exchange(grant, status, report, nil, "RESULT"); got.Status != "COMPLETE" || got.GetReceiptId() != receiptID {
		t.Fatalf("status result = %v", got)
	}
	if got, _ := exchange(grant, open, report, nil, "RESULT"); got.Status != "COMPLETE" || got.GetReceiptId() != receiptID {
		t.Fatalf("replay result = %v", got)
	}
	readGrant := tempFileGrant{entryID: published.EntryID}
	readAck, readBytes := exchange(readGrant, &protocol.FileOpen{Mode: "read"}, nil, nil, "READ")
	if string(readBytes) != string(content) || readAck.Size == nil || *readAck.Size != size || readAck.Sha256 != open.Sha256 {
		t.Fatalf("read = %q, %+v", readBytes, readAck)
	}
}
