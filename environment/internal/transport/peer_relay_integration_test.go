//go:build linux || darwin

package transport

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

func TestPeerRelayCopiesFilesAndExecutesBetweenDaemons(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	environmentID := uuid.New()
	initiatorKey, targetKey := grantTestKey(t), grantTestKey(t)
	initiatorSession, initiatorStudio := peerRelayOuter(t, ctx)
	targetSession, targetStudio := peerRelayOuter(t, ctx)
	defer initiatorSession.Close()
	defer initiatorStudio.Close()
	defer targetSession.Close()
	defer targetStudio.Close()

	manager, err := temp.Open(t.TempDir(), environmentID)
	if err != nil {
		t.Fatal(err)
	}
	_, execTarget, execution := execFixture(t)

	targetCtx, stopTarget := context.WithCancel(context.Background())
	defer stopTarget()
	ready := make(chan struct{})
	close(ready)
	target := &ControlConnection{
		session: targetSession, localKey: targetKey, ctx: targetCtx, ready: ready,
		temporary: manager,
	}
	target.host, err = capability.NewHost([]capability.Registration{
		{
			Name: "file", Version: 1,
			PeerStreams: map[string]capability.PeerStream{
				"file": {Serve: target.ServeFilePeer, Admit: RecordFilePeerAdmission(manager)},
			},
		},
		{
			Name: "exec", Version: 1,
			PeerStreams: map[string]capability.PeerStream{
				"exec": {Serve: execTarget.ServePeer, Admit: execTarget.RecordPeerAdmission},
			},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	go target.acceptPeerStreams()
	grantTestEnableCapabilities(t, ctx, target, []*protocol.CapabilityDescriptor{
		{Name: "exec", Version: 1}, {Name: "file", Version: 1},
	}, "file", "exec")

	fileOperation := uuid.New()
	fileExecution, fileTurn := uuid.New(), uuid.New()
	workdir := t.TempDir()
	sourcePath := filepath.Join(workdir, "source.bin")
	destinationPath := filepath.Join(workdir, "received.bin")
	readData := []byte("read from the remote daemon")
	if err := os.WriteFile(sourcePath, readData, 0600); err != nil {
		t.Fatal(err)
	}
	fileScope, err := proto.Marshal(&protocol.FileStreamGrant{
		Kind: &protocol.FileStreamGrant_Copy{Copy: &protocol.FileCopyGrant{
			ExecutionId: fileExecution, TurnId: fileTurn, ReadPath: sourcePath, WritePath: destinationPath,
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	execScope, err := proto.Marshal(execGrantMessage(execution))
	if err != nil {
		t.Fatal(err)
	}
	if err := target.applyGrantUpdate(&protocol.GrantUpdate{
		Sequence: 1,
		Grants: []*protocol.Grant{
			{Key: &protocol.GrantKey{SubjectKey: initiatorKey.Public}},
			{Key: &protocol.GrantKey{SubjectKey: initiatorKey.Public, StreamType: "file", Reference: fileOperation}, Params: fileScope},
			{Key: &protocol.GrantKey{SubjectKey: initiatorKey.Public, StreamType: "exec", Reference: execution.operationID}, Params: execScope},
		},
	}); err != nil {
		t.Fatal(err)
	}

	brokerDone := make(chan error, 1)
	go peerRelayBroker(ctx, initiatorStudio, targetStudio, brokerDone)
	initiatorCtx, stopInitiator := context.WithCancel(context.Background())
	defer stopInitiator()
	initiator := &ControlConnection{session: initiatorSession, localKey: initiatorKey, ctx: initiatorCtx}
	peerTarget := PeerTarget{
		EnvironmentID: environmentID, DaemonInstanceID: uuid.New(),
		PublicKey: base64.RawURLEncoding.EncodeToString(targetKey.Public),
	}
	peer, release, err := initiator.PeerSession(ctx, peerTarget)
	if err != nil {
		t.Fatalf("opening relayed peer session: %v", err)
	}
	defer release()
	select {
	case err := <-brokerDone:
		if err != nil {
			t.Fatalf("relay broker: %v", err)
		}
	case <-ctx.Done():
		t.Fatal("relay did not connect both Daemons")
	}

	var stdout, stderr bytes.Buffer
	outcome, err := StartExec(ctx, peer, execution.operationID, &protocol.ExecStart{
		Workdir: execution.workdir, Argv: []string{"sh", "-c", "printf relay-exec"},
	}, &stdout, &stderr)
	if err != nil || outcome.GetState() != protocol.ExecOutcome_EXITED || outcome.GetExitCode() != 0 || stdout.String() != "relay-exec" || stderr.Len() != 0 {
		t.Fatalf("StartExec = outcome %v, stdout %q, stderr %q, error %v", outcome, stdout.String(), stderr.String(), err)
	}

	// Replace the selected relay after the caller acquired its lease but before
	// copy OPEN, as when a local source is still being hashed during upgrade.
	copyPeer := initiator.CopyStreamOpener(peer)
	direct, directTarget := grantTestMuxPair(t, ctx, initiatorKey, targetKey)
	defer direct.Close()
	defer directTarget.Close()
	if selected := target.registerPeer(directTarget, initiatorKey.Public, peerP2P, false); selected != directTarget {
		t.Fatal("target did not register direct route")
	}
	if selected := initiator.registerPeer(direct, targetKey.Public, peerP2P, true); selected != direct {
		t.Fatal("direct route did not replace the acquired relay")
	}
	if _, err := peer.OpenStream(ctx, "file", nil, 2); err == nil {
		t.Fatal("old relay granted a new OPEN after route replacement")
	}

	upload := []byte("uploaded after the authenticated relay was replaced")
	digest := sha256.Sum256(upload)
	status, err := UploadCopy(ctx, copyPeer, fileOperation, bytes.NewReader(upload), int64(len(upload)), hex.EncodeToString(digest[:]))
	if err != nil || status != temp.CopyComplete {
		t.Fatalf("UploadCopy = %q, %v", status, err)
	}
	gotUpload, err := os.ReadFile(destinationPath)
	if err != nil || !bytes.Equal(gotUpload, upload) {
		t.Fatalf("uploaded destination = %q, %v", gotUpload, err)
	}

	reader, size, gotDigest, err := OpenCopyRead(ctx, copyPeer, fileOperation)
	if err != nil {
		t.Fatalf("OpenCopyRead: %v", err)
	}
	gotRead, readErr := io.ReadAll(reader)
	closeErr := reader.Close()
	readDigest := sha256.Sum256(readData)
	if readErr != nil || closeErr != nil || !bytes.Equal(gotRead, readData) || size != int64(len(readData)) || gotDigest != hex.EncodeToString(readDigest[:]) {
		t.Fatalf("OpenCopyRead = %q, size %d, digest %q, errors %v/%v", gotRead, size, gotDigest, readErr, closeErr)
	}
}

func peerRelayOuter(t *testing.T, ctx context.Context) (*mux.Session, *mux.Session) {
	t.Helper()
	left, right := net.Pipe()
	client, studio := relayTestOuter(t, ctx, left, right)
	return client, studio
}

func peerRelayBroker(ctx context.Context, sourceStudio, targetStudio *mux.Session, done chan<- error) {
	source, err := sourceStudio.AcceptStream(ctx)
	if err != nil {
		done <- err
		return
	}
	target, err := targetStudio.OpenStream(ctx, "relay", nil, relayPriority)
	if err != nil {
		_ = source.Reset(mux.Cancel)
		done <- err
		return
	}
	if _, err := target.WaitOpen(ctx); err != nil {
		_ = source.Reset(mux.Cancel)
		_ = target.Reset(mux.Cancel)
		done <- err
		return
	}
	if err := source.Accept(nil); err != nil {
		_ = target.Reset(mux.Cancel)
		done <- err
		return
	}
	done <- nil
	copyRelayStream(ctx, source, target)
}

func copyRelayStream(ctx context.Context, left, right *mux.Stream) {
	done := make(chan struct{}, 2)
	pipe := func(dst, src *mux.Stream) {
		_, _ = io.Copy(dst, src)
		_ = dst.CloseWrite()
		done <- struct{}{}
	}
	go pipe(left, right)
	go pipe(right, left)
	select {
	case <-ctx.Done():
		_ = left.Reset(mux.Cancel)
		_ = right.Reset(mux.Cancel)
	case <-done:
		select {
		case <-done:
		case <-ctx.Done():
			_ = left.Reset(mux.Cancel)
			_ = right.Reset(mux.Cancel)
		}
	}
}
