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
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"google.golang.org/protobuf/proto"
)

func TestCopyGrantScopeAndLocalPublish(t *testing.T) {
	grant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "output.bin")}
	if !grant.valid() {
		t.Fatal("valid upload scope rejected")
	}
	for _, tc := range []copyGrant{
		{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "upload"},
		{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: "not-an-id", Mode: "read", Path: grant.Path},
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
	connection := &ControlConnection{temporary: manager}
	authorized := 0
	publish := func(id, destination string, bytes []byte, size int64, sha string) string {
		return connection.PublishLocalCopy(context.Background(), grant.ExecutionID, grant.TurnID, id, destination,
			bytesReader(bytes), size, sha, func(context.Context) error {
				authorized++
				return nil
			})
	}
	localID := uuid.New()
	if got := publish(localID, path, content, int64(len(content)), hex.EncodeToString(digest[:])); got != temp.CopyComplete {
		t.Fatalf("publish status = %q", got)
	}
	if got := manager.CopyStatus(grant.ExecutionID, grant.TurnID, localID); got != temp.CopyComplete {
		t.Fatalf("local publication receipt = %q", got)
	}
	duplicatePath := filepath.Join(dir, "duplicate.bin")
	if got := publish(localID, duplicatePath, []byte("replacement"), int64(len("replacement")), hex.EncodeToString(sha256Bytes([]byte("replacement")))); got != temp.CopyComplete {
		t.Fatalf("duplicate operation receipt = %q, want original result", got)
	}
	if _, err := os.Stat(duplicatePath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("duplicate operation published bytes: %v", err)
	}
	actual, err := os.ReadFile(path)
	if err != nil || string(actual) != string(content) {
		t.Fatalf("existing destination changed: %q, %v", actual, err)
	}
	if authorized != 1 {
		t.Fatalf("local publication authorization calls = %d, want one", authorized)
	}
	if got := publish(uuid.New(), filepath.Join(dir, "size.bin"), content, int64(len(content)+1), hex.EncodeToString(digest[:])); got != temp.CopySizeMismatch {
		t.Fatalf("size mismatch status = %q", got)
	}
	if got := publish(uuid.New(), filepath.Join(dir, "digest.bin"), content, int64(len(content)), hex.EncodeToString(sha256Bytes([]byte("wrong")))); got != temp.CopyDigestMismatch {
		t.Fatalf("digest mismatch status = %q", got)
	}
	// Cancellation at the final publication gate must clean the verified staging file
	// and record a definitive failure without creating the destination.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	cancelID := uuid.New()
	cancelPath := filepath.Join(dir, "cancelled.bin")
	got := connection.PublishLocalCopy(ctx, grant.ExecutionID, grant.TurnID, cancelID, cancelPath,
		bytesReader(content), int64(len(content)), hex.EncodeToString(digest[:]), func(context.Context) error {
			cancel()
			return nil
		})
	if got != temp.CopyFailed || manager.CopyStatus(grant.ExecutionID, grant.TurnID, cancelID) != temp.CopyFailed {
		t.Fatalf("cancelled publication result = %q", got)
	}
	for _, file := range []string{cancelPath, cancelPath + ".part"} {
		if _, err := os.Stat(file); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("cancelled publication left %s: %v", file, err)
		}
	}
	if _, err := os.Stat(path + ".part"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("staging file remains: %v", err)
	}
}

func TestCopyUploadLostReceiptIsReconciledByReadyControlReceipt(t *testing.T) {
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

	readGrant := &copyGrant{ExecutionID: grant.ExecutionID, TurnID: grant.TurnID, OperationID: grant.OperationID, Mode: "read", Path: path}
	apiUploadContent := []byte("upload helper round trip")
	apiUploadDigest := sha256.Sum256(apiUploadContent)
	apiUploadGrant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "api-upload.bin")}
	var writeOpens atomic.Int32
	carrierDeadline := time.Now().Add(time.Minute)
	go func() {
		for {
			incoming, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			var request copyFileOpen
			if decodeBoundCopyOpen(incoming.Params(), &request) {
				if request.OperationID == grant.OperationID && request.Mode == "upload" {
					writeOpens.Add(1)
				}
				if request.OperationID == apiUploadGrant.OperationID {
					go serveCopyFileUntil(ctx, incoming, apiUploadGrant, manager, carrierDeadline)
					continue
				}
				switch request.Mode {
				case "read":
					go serveCopyFileUntil(ctx, incoming, readGrant, manager, carrierDeadline)
				default:
					go serveCopyFileUntil(ctx, incoming, grant, manager, carrierDeadline)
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

	if got := queryCopyReceipt(t, ctx, manager, grant); got != protocol.EnvOperationReceipt_COMPLETE {
		t.Fatalf("READY control copy receipt = %s, want COMPLETE", got)
	}
	status, err := UploadCopy(ctx, client, grant.OperationID, bytesReader(content), int64(len(content)), hex.EncodeToString(digest[:]))
	if err != nil || status != temp.CopyComplete {
		t.Fatalf("duplicate upload result = %q, %v", status, err)
	}
	if got := writeOpens.Load(); got != 2 {
		t.Fatalf("upload OPEN count including duplicate = %d, want 2", got)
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

// The fixed post-deadline carrier tail lets a delivered OPEN seal NOT_STARTED once.
func TestCopyExpiredUploadReceiptIsImmutable(t *testing.T) {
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
	path := filepath.Join(t.TempDir(), "expired.bin")
	grant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: path}
	deadline := time.Now().Add(-time.Second)
	invalidGrant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "invalid.bin")}
	invalidDeadline := time.Now().Add(time.Minute)
	go func() {
		for {
			stream, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			var open copyFileOpen
			_ = decodeBoundCopyOpen(stream.Params(), &open)
			if open.OperationID == invalidGrant.OperationID {
				go serveCopyFileUntil(ctx, stream, invalidGrant, manager, invalidDeadline)
			} else {
				go serveCopyFileUntil(ctx, stream, grant, manager, deadline)
			}
		}
	}()
	content := []byte("must not publish")
	digest := sha256.Sum256(content)
	status, err := UploadCopy(ctx, client, grant.OperationID, bytesReader(content), int64(len(content)), hex.EncodeToString(digest[:]))
	if err != nil || status != temp.CopyNotStarted {
		t.Fatalf("expired upload result = %q, %v", status, err)
	}
	if got := manager.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID); got != temp.CopyNotStarted {
		t.Fatalf("stored receipt = %s, want NOT_STARTED", got)
	}
	status, err = UploadCopy(ctx, client, grant.OperationID, bytesReader(content), int64(len(content)), hex.EncodeToString(digest[:]))
	if err != nil || status != temp.CopyNotStarted {
		t.Fatalf("duplicate expired upload result = %q, %v", status, err)
	}
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expired upload created destination: %v", err)
	}
	invalidParams, err := json.Marshal(copyFileOpen{Mode: "upload", OperationID: invalidGrant.OperationID, SHA256: hex.EncodeToString(digest[:])})
	if err != nil {
		t.Fatal(err)
	}
	invalidStream, err := client.OpenStream(ctx, "file", invalidParams, 2)
	if err != nil {
		t.Fatal(err)
	}
	ack, err := invalidStream.WaitOpen(ctx)
	message, decodeErr := decodeCopyMessage(ack)
	if err != nil || decodeErr != nil || message.Status != "RESULT" {
		t.Fatalf("invalid upload acknowledgment = %s, %v, %v", ack, err, decodeErr)
	}
	if err := invalidStream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if result, err := readCopyResult(invalidStream); err != nil || result != temp.CopyNotStarted {
		t.Fatalf("bound-invalid upload result = %q, %v", result, err)
	}
	if got := manager.CopyStatus(invalidGrant.ExecutionID, invalidGrant.TurnID, invalidGrant.OperationID); got != temp.CopyNotStarted {
		t.Fatalf("bound-invalid stored receipt = %q", got)
	}
	if _, err := os.Stat(invalidGrant.Path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("bound-invalid upload created destination: %v", err)
	}
}

// A reset before SEND reaches the publisher proves no publication attempt was accepted.
func TestCopyUploadAckFailureRecordsNotStarted(t *testing.T) {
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
	grant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "ack-failed.bin")}
	deadline := time.Now().Add(time.Minute)
	delivered := make(chan struct{})
	go func() {
		stream, err := daemon.AcceptStream(ctx)
		if err == nil {
			close(delivered)
			<-stream.Context().Done()
			serveCopyFileUntil(ctx, stream, grant, manager, deadline)
		}
	}()
	params, err := json.Marshal(copyFileOpen{Mode: "upload", OperationID: grant.OperationID,
		Size: int64Pointer(1), SHA256: hex.EncodeToString(sha256Bytes([]byte("x")))})
	if err != nil {
		t.Fatal(err)
	}
	stream, err := client.OpenStream(ctx, "file", params, 2)
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-delivered:
	case <-ctx.Done():
		t.Fatal("upload OPEN was not delivered")
	}
	if err := stream.Reset(mux.Cancel); err != nil {
		t.Fatal(err)
	}
	for status := manager.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID); status == temp.CopyUnknown || status == temp.CopyPending; status = manager.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID) {
		select {
		case <-ctx.Done():
			t.Fatal("publisher did not seal failed ACK")
		case <-time.After(time.Millisecond):
		}
	}
	if got := manager.CopyStatus(grant.ExecutionID, grant.TurnID, grant.OperationID); got != temp.CopyNotStarted {
		t.Fatalf("failed ACK receipt = %q, want NOT_STARTED", got)
	}
	if _, err := os.Stat(grant.Path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("failed ACK created destination: %v", err)
	}
}

// The carrier cutoff rejects new reads and cancels an already admitted upload transfer.
func TestCopyCarrierCutoffStopsTransfersOutsideEvidenceTail(t *testing.T) {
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
	dir := t.TempDir()
	readPath := filepath.Join(dir, "source.bin")
	if err := os.WriteFile(readPath, []byte("source"), 0600); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(300 * time.Millisecond)
	uploadGrant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(dir, "destination.bin")}
	readGrant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "read", Path: readPath}
	readDeadline := deadline.Add(-time.Second)
	go func() {
		for {
			stream, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			var open copyFileOpen
			if !decodeBoundCopyOpen(stream.Params(), &open) {
				_ = stream.Reset(mux.Unauthorized)
				continue
			}
			if open.OperationID == readGrant.OperationID {
				go serveCopyFileUntil(ctx, stream, readGrant, manager, readDeadline)
			} else {
				go serveCopyFileUntil(ctx, stream, uploadGrant, manager, deadline)
			}
		}
	}()
	if reader, _, _, err := OpenCopyRead(ctx, client, readGrant.OperationID); err == nil {
		_ = reader.Close()
		t.Fatal("COPY READ was admitted after the carrier cutoff")
	}
	if got := manager.CopyStatus(readGrant.ExecutionID, readGrant.TurnID, readGrant.OperationID); got != temp.CopyUnknown {
		t.Fatalf("COPY READ wrote publisher receipt %q", got)
	}
	content := []byte("upload")
	digest := sha256.Sum256(content)
	params, err := json.Marshal(copyFileOpen{Mode: "upload", OperationID: uploadGrant.OperationID,
		Size: int64Pointer(int64(len(content))), SHA256: hex.EncodeToString(digest[:])})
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
		t.Fatalf("upload acknowledgment = %s, %v, %v", ack, err, decodeErr)
	}
	for status := manager.CopyStatus(uploadGrant.ExecutionID, uploadGrant.TurnID, uploadGrant.OperationID); status == temp.CopyPending; status = manager.CopyStatus(uploadGrant.ExecutionID, uploadGrant.TurnID, uploadGrant.OperationID) {
		select {
		case <-ctx.Done():
			t.Fatal("carrier cutoff did not terminate upload")
		case <-time.After(time.Millisecond):
		}
	}
	if got := manager.CopyStatus(uploadGrant.ExecutionID, uploadGrant.TurnID, uploadGrant.OperationID); got != temp.CopyFailed {
		t.Fatalf("active upload terminal result = %q, want FAILED", got)
	}
	if _, err := os.Stat(uploadGrant.Path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("cutoff upload published destination: %v", err)
	}
	if _, err := os.Stat(uploadGrant.Path + ".part"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("cutoff upload left staged part: %v", err)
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

// Uses the production READY control receipt path, independent of the copy carrier.
func queryCopyReceipt(t *testing.T, ctx context.Context, manager *temp.Manager, grant *copyGrant) protocol.EnvOperationReceipt_CopyOutcome {
	t.Helper()
	left, right := net.Pipe()
	daemon, studio := relayTestOuter(t, ctx, left, right)
	defer daemon.Close()
	defer studio.Close()
	control, err := daemon.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	peer, err := studio.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := peer.Accept(nil); err != nil {
		t.Fatal(err)
	}
	environment := uuid.New()
	connection := &ControlConnection{control: control, session: daemon, ready: make(chan struct{}),
		environmentID: environment, temporary: manager}
	if err := connection.Send(ctx, &protocol.Envelope{
		MessageType: protocol.MessageType_READY, EnvironmentId: &environment,
		Payload: &protocol.Envelope_Ready{Ready: &protocol.Ready{
			DaemonVersion: proto.String("1.3.6"), HostInfo: &protocol.HostInfo{
				OperatingSystem: protocol.OperatingSystem_LINUX, Architecture: protocol.Architecture_AMD64,
				TimeZone: proto.String("UTC"), UserName: proto.String("fixture"),
				HomeDirectory: proto.String("/var/empty"), TempDirectory: proto.String("/tmp"),
			}, RuntimeStatus: &protocol.RuntimeSnapshot{Revision: proto.Int64(1), Status: &protocol.RuntimeBody{
				DaemonVersion: proto.String("1.3.6"), Configuration: &protocol.ConfigurationStatus{AppliedVersion: proto.Int64(1)},
			}},
		}},
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := protocol.ReadFrame(peer); err != nil {
		t.Fatal(err)
	}
	receiveErr := make(chan error, 1)
	go func() {
		_, err := connection.Receive(ctx)
		receiveErr <- err
	}()
	key := &protocol.EnvOperationKey{Kind: protocol.EnvOperationKey_COPY, OperationId: grant.OperationID,
		SourceExecutionId: grant.ExecutionID, TurnId: grant.TurnID}
	query := &protocol.EnvOperationReceiptQuery{RequestId: uuid.New(), Operations: []*protocol.EnvOperationKey{key}}
	encoded, err := protocol.MarshalEnvelope(&protocol.Envelope{
		MessageType: protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY, EnvironmentId: &environment,
		Payload: &protocol.Envelope_EnvOperationReceiptQuery{EnvOperationReceiptQuery: query},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(peer, encoded); err != nil {
		t.Fatal(err)
	}
	stop := context.AfterFunc(ctx, func() { _ = studio.Close() })
	defer stop()
	encoded, err = protocol.ReadFrame(peer)
	if err != nil {
		select {
		case receiveErr := <-receiveErr:
			t.Fatalf("control receive ended before replying: %v (read: %v)", receiveErr, err)
		default:
			t.Fatal(err)
		}
	}
	envelope, err := protocol.UnmarshalEnvelope(encoded)
	if err != nil {
		t.Fatal(err)
	}
	result := envelope.GetEnvOperationReceiptResult()
	if result.GetRequestId() != query.RequestId || len(result.GetReceipts()) != 1 || !proto.Equal(result.Receipts[0].GetOperation(), key) {
		t.Fatalf("unexpected control receipt: %v", result)
	}
	return result.Receipts[0].GetCopy()
}

func TestCopyNotStartedControlReceiptUsesGeneratedOutcome(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	manager, err := temp.Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	grant := &copyGrant{ExecutionID: uuid.New(), TurnID: uuid.New(), OperationID: uuid.New(), Mode: "upload", Path: filepath.Join(t.TempDir(), "not-started.bin")}
	if got := manager.RecordCopyNotStarted(grant.ExecutionID, grant.TurnID, grant.OperationID, time.Now().Add(time.Minute)); got != temp.CopyNotStarted {
		t.Fatalf("recorded outcome = %q", got)
	}
	if got := queryCopyReceipt(t, ctx, manager, grant); got != protocol.EnvOperationReceipt_NOT_STARTED {
		t.Fatalf("READY control outcome = %s, want NOT_STARTED", got)
	}
}
