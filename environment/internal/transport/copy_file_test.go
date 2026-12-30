package transport

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

func TestFileCopyUsesEndToEndOpenAndGrantAuthority(t *testing.T) {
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
	execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
	directory := t.TempDir()
	sourcePath := filepath.Join(directory, "source.bin")
	destinationPath := filepath.Join(directory, "destination.bin")
	content := []byte("verified copy bytes")
	digest := sha256.Sum256(content)
	if err := os.WriteFile(sourcePath, content, 0600); err != nil {
		t.Fatal(err)
	}
	grant := &protocol.FileCopyGrant{ExecutionId: execution, ControlId: turn, ReadPath: sourcePath, WritePath: destinationPath}
	fileServer := &ControlConnection{temporary: manager}
	var refs = make(chan string, 4)
	go func() {
		for {
			incoming, err := daemon.AcceptStream(ctx)
			if err != nil {
				return
			}
			var envelope protocol.EndToEndOpen
			if err := proto.Unmarshal(incoming.Params(), &envelope); err != nil || envelope.GetReference() != decimalReference(operation) {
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
			go fileServer.serveFileGrantWithCopyHooks(ctx, incoming, envelope.GetReference(), envelope.GetParams(), fileGrant, nil, nil)
		}
	}()
	status, err := UploadCopy(ctx, client, operation, bytes.NewReader(content), int64(len(content)), hex.EncodeToString(digest[:]))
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
			if ref != decimalReference(operation) {
				t.Fatalf("OPEN reference = %q, want %d", ref, operation)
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
	manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	connection := &ControlConnection{temporary: manager}
	execution, turn, operation := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
	content := []byte("local publication")
	digest := sha256.Sum256(content)
	path := filepath.Join(t.TempDir(), "destination.bin")
	var authorized int
	publish := func(id int64, destination string, data []byte) string {
		sum := sha256.Sum256(data)
		return connection.PublishLocalCopy(context.Background(), execution, turn, id, destination, bytes.NewReader(data),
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
	badID := nextNumericTestID()
	if status := connection.PublishLocalCopy(context.Background(), execution, turn, badID, filepath.Join(t.TempDir(), "bad.bin"),
		bytes.NewReader(content), int64(len(content)+1), hex.EncodeToString(digest[:]), func(context.Context) error { return nil }); status != temp.CopySizeMismatch {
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
	manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	open := &protocol.FileOpen{Mode: "read"}
	params, err := proto.Marshal(open)
	if err != nil {
		t.Fatal(err)
	}
	reference := nextNumericTestID()
	outer, err := proto.Marshal(&protocol.EndToEndOpen{Reference: decimalReference(reference), Params: params})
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
		ExecutionId: nextNumericTestID(), ControlId: nextNumericTestID(),
	}}}
	go server.serveFileGrantWithCopyHooks(ctx, incoming, decimalReference(reference), params, grant, nil, nil)
	if _, err := stream.WaitOpen(ctx); err == nil {
		t.Fatal("missing read path was admitted")
	}
}

func TestCopySkipsCanceledOpenAndNeverReplaysRefusedUpload(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	local, remote := grantTestKey(t), grantTestKey(t)
	relay, target := grantTestMuxPair(t, ctx, local, remote)
	defer relay.Close()
	defer target.Close()
	direct, peer := grantTestMuxPair(t, ctx, local, remote)
	defer direct.Close()
	defer peer.Close()
	connection := &ControlConnection{ctx: ctx, localKey: local}
	opener := connection.CopyStreamOpener(relay, PeerTarget{P2P: &PeerNetwork{}})
	canceled, stop := context.WithCancel(ctx)
	stop()
	if _, _, _, err := OpenCopyRead(canceled, opener, nextNumericTestID()); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled read = %v", err)
	}

	done := make(chan error, 1)
	go func() {
		digest := sha256.Sum256(nil)
		_, err := UploadCopy(ctx, opener, nextNumericTestID(), bytes.NewReader(nil), 0, hex.EncodeToString(digest[:]))
		done <- err
	}()
	incoming, err := target.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	// A canceled OPEN consumes no ID. Switch routes only after dispatch.
	if incoming.ID() != 1 {
		t.Fatalf("upload stream ID = %d, want 1", incoming.ID())
	}
	connection.registerPeer(direct, remote.Public, peerP2P, true)
	if selected, _ := connection.currentPeer(remote.Public); selected != direct {
		t.Fatal("direct route not selected")
	}
	if err := incoming.Reset(mux.RefusedStream); err != nil {
		t.Fatal(err)
	}
	err = <-done
	if reset, ok := errors.AsType[*mux.Error](err); !ok || reset.Code != mux.RefusedStream {
		t.Fatalf("upload error = %v, want REFUSED_STREAM", err)
	}
	// A replay would have consumed the first ID on the replacement route.
	probe, err := opener.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	if probe.ID() != 1 {
		t.Fatalf("replacement stream ID = %d, want 1", probe.ID())
	}
}

func TestPublishLocalCopyCleansUpBeforePublication(t *testing.T) {
	manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	connection := &ControlConnection{temporary: manager}
	content := []byte("verified bytes")
	for _, tc := range []struct {
		name     string
		digest   [sha256.Size]byte
		want     string
		wantAuth bool
	}{
		{"digest mismatch", sha256.Sum256(nil), temp.CopyDigestMismatch, false},
		{"canceled during authorization", sha256.Sum256(content), temp.CopyFailed, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			dir := t.TempDir()
			path := filepath.Join(dir, "destination.bin")
			status := connection.PublishLocalCopy(ctx, nextNumericTestID(), nextNumericTestID(), nextNumericTestID(), path,
				bytes.NewReader(content), int64(len(content)), hex.EncodeToString(tc.digest[:]), func(context.Context) error {
					cancel()
					return nil
				})
			if status != tc.want || (ctx.Err() != nil) != tc.wantAuth {
				t.Fatalf("status = %q, want %q; context = %v", status, tc.want, ctx.Err())
			}
			if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
				t.Fatalf("expected empty destination directory, got %v, %v", entries, err)
			}
		})
	}
}

func TestCopyAdmissionReclaimsSlotsOnEarlyRejectCancelAndReadMode(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	client, server := p2pTestMuxPair(t, ctx)
	defer client.Close()
	defer server.Close()

	manager, err := temp.Open(t.TempDir(), uuid.New(), productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	conn := &ControlConnection{temporary: manager}
	admit := RecordFilePeerAdmission(manager)

	dir := t.TempDir()
	sourcePath := filepath.Join(dir, "source.bin")
	content := []byte("dual-path source bytes")
	digest := sha256.Sum256(content)
	if err := os.WriteFile(sourcePath, content, 0600); err != nil {
		t.Fatal(err)
	}

	readParams, err := proto.Marshal(&protocol.FileOpen{Mode: "read"})
	if err != nil {
		t.Fatal(err)
	}
	badModeParams, err := proto.Marshal(&protocol.FileOpen{Mode: "status"})
	if err != nil {
		t.Fatal(err)
	}
	badUploadSize := int64(len(content))
	validUploadParams, err := proto.Marshal(&protocol.FileOpen{Mode: "upload", Size: &badUploadSize, Sha256: hex.EncodeToString(digest[:])})
	if err != nil {
		t.Fatal(err)
	}

	// Exhaust well past copyOutcomeLimit (4096) with read-mode on dual-path grants,
	// invalid params, relative write paths, and pre-canceled streams.
	const iterations = 4096 + 32
	for i := range iterations {
		execID, controlID, opID := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
		writePath := filepath.Join(dir, "dest-"+decimalReference(opID)+".bin")
		if i%5 == 2 {
			writePath = "relative/dest.bin"
		}
		fileGrant := &protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Copy{Copy: &protocol.FileCopyGrant{
			ExecutionId: execID, ControlId: controlID, ReadPath: sourcePath, WritePath: writePath,
		}}}
		scope, err := proto.Marshal(fileGrant)
		if err != nil {
			t.Fatal(err)
		}
		if !admit(decimalReference(opID), scope) {
			t.Fatalf("RecordFilePeerAdmission refused at iteration %d (leaked copy admission slots)", i)
		}
		var (
			params   []byte
			serveCtx = ctx
		)
		switch i % 5 {
		case 0:
			// Dual-path grant opened in "read" mode: never enters BeginCopy.
			params = readParams
		case 1:
			params = badModeParams
		case 2:
			params = validUploadParams // rejected due to relative WritePath
		case 3:
			params = []byte{0xff, 0xff} // invalid FileOpen protobuf
		case 4:
			params = validUploadParams
			canceled, stop := context.WithCancel(ctx)
			stop()
			serveCtx = canceled // pre-canceled stream before BeginCopy
		}
		out, err := client.OpenStream(ctx, "file", nil, 2)
		if err != nil {
			t.Fatalf("OpenStream %d: %v", i, err)
		}
		in, err := server.AcceptStream(ctx)
		if err != nil {
			t.Fatalf("AcceptStream %d: %v", i, err)
		}
		if i%5 == 0 {
			done := make(chan struct{})
			go func() {
				defer close(done)
				conn.ServeFilePeer(serveCtx, in, decimalReference(opID), 0, params, scope)
			}()
			if _, err := out.WaitOpen(ctx); err != nil {
				t.Fatalf("read WaitOpen %d: %v", i, err)
			}
			_ = out.CloseWrite()
			if _, err := io.ReadAll(out); err != nil {
				t.Fatalf("read body %d: %v", i, err)
			}
			<-done
		} else {
			conn.ServeFilePeer(serveCtx, in, decimalReference(opID), 0, params, scope)
			_, _ = out.WaitOpen(ctx)
			_ = out.Close()
		}
	}

	// Dual-path grant: "read" mode FIRST followed by "upload" mode SECOND with the SAME operationID must succeed!
	dualExec, dualTurn, dualOp := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
	dualDest := filepath.Join(dir, "dual-dest.bin")
	dualScope, err := proto.Marshal(&protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Copy{Copy: &protocol.FileCopyGrant{
		ExecutionId: dualExec, ControlId: dualTurn, ReadPath: sourcePath, WritePath: dualDest,
	}}})
	if err != nil {
		t.Fatal(err)
	}
	if !admit(decimalReference(dualOp), dualScope) {
		t.Fatal("dual-path read admission refused after >4096 early exits")
	}
	outR, err := client.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	inR, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		conn.ServeFilePeer(ctx, inR, decimalReference(dualOp), 0, readParams, dualScope)
	}()
	if _, err := outR.WaitOpen(ctx); err != nil {
		t.Fatalf("dual read WaitOpen: %v", err)
	}
	_ = outR.CloseWrite()
	gotRead, err := io.ReadAll(outR)
	if err != nil || string(gotRead) != string(content) {
		t.Fatalf("dual read = %q, %v", gotRead, err)
	}
	<-readDone

	// Now upload using the same dual-path grant and operationID.
	if !admit(decimalReference(dualOp), dualScope) {
		t.Fatal("dual-path upload admission refused after read mode")
	}
	if status, started := manager.BeginCopy(dualExec, dualTurn, dualOp); !started || status != temp.CopyPending {
		t.Fatalf("dual-path BeginCopy after read = %q, %t; want PENDING, true", status, started)
	}
	manager.FinishCopy(dualExec, dualTurn, dualOp, temp.CopyComplete)
	if got := manager.CopyStatus(dualExec, dualTurn, dualOp); got != temp.CopyComplete {
		t.Fatalf("dual-path CopyStatus = %q; want COMPLETE", got)
	}
	// Unseen operation can still settle NOT_STARTED (history not polluted by read/early rejects).
	if got := manager.ReconcileCopyAbsent(nextNumericTestID(), nextNumericTestID(), nextNumericTestID()); got != temp.CopyNotStarted {
		t.Fatalf("unseen ReconcileCopyAbsent = %q; want NOT_STARTED", got)
	}

	// Concurrent same-key admission: Stream A early-rejects must NOT remove Stream B's pending admission.
	concExec, concTurn, concOp := nextNumericTestID(), nextNumericTestID(), nextNumericTestID()
	concScope, err := proto.Marshal(&protocol.FileStreamGrant{Kind: &protocol.FileStreamGrant_Copy{Copy: &protocol.FileCopyGrant{
		ExecutionId: concExec, ControlId: concTurn, ReadPath: sourcePath, WritePath: filepath.Join(dir, "conc.bin"),
	}}})
	if err != nil {
		t.Fatal(err)
	}
	if !admit(decimalReference(concOp), concScope) {
		t.Fatal("concurrent stream A admission refused")
	}
	if !admit(decimalReference(concOp), concScope) {
		t.Fatal("concurrent stream B admission refused")
	}
	outA, err := client.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	inA, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	conn.ServeFilePeer(ctx, inA, decimalReference(concOp), 0, badModeParams, concScope)
	_, _ = outA.WaitOpen(ctx)
	_ = outA.Close()

	// Stream B's admission must still protect against premature NOT_STARTED and allow BeginCopy.
	if got := manager.ReconcileCopyAbsent(concExec, concTurn, concOp); got != temp.CopyUnknown {
		t.Fatalf("pre-handler ReconcileCopyAbsent for stream B = %q; want UNKNOWN", got)
	}
	if status, started := manager.BeginCopy(concExec, concTurn, concOp); !started || status != temp.CopyPending {
		t.Fatalf("stream B BeginCopy after stream A reject = %q, %t; want PENDING, true", status, started)
	}
}
