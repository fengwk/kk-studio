package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

// Cancellation after the peer admits the inner exec OPEN releases the session without asking for status or exit evidence.
func TestExecDaemonCancellationAfterOpenReleasesPeer(t *testing.T) {
	const targetID = "333"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	targetData := json.RawMessage(`{"operationId":"9007199254740993","target":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`)
	var requests []executionipc.Request
	relayOpened := false
	type relayPair struct {
		source *mux.Session
		target *mux.Session
	}
	pairReady := make(chan relayPair, 1)
	d := execDaemon{
		forward: func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
			requests = append(requests, executionipc.Request{Operation: request.Operation, Args: append([]string(nil), request.Args...)})
			return targetData, nil
		},
		openPeer: func(ctx context.Context, target transport.PeerTarget) (*mux.Session, func(), error) {
			if relayOpened {
				return nil, nil, fmt.Errorf("unexpected second peer open")
			}
			relayOpened = true
			if target.EnvironmentID != 333 || target.DaemonInstanceID != "daemon-instance" || target.PublicKey != "peer-key" || target.P2P == nil {
				return nil, nil, fmt.Errorf("peer target = %+v, want environment %q", target, targetID)
			}
			left, right := net.Pipe()
			targetReady := make(chan *mux.Session, 1)
			targetErr := make(chan error, 1)
			go func() {
				session, err := mux.Accept(ctx, right, mux.Config{})
				if err != nil {
					targetErr <- err
					return
				}
				targetReady <- session
			}()
			source, err := mux.Dial(ctx, left, mux.Config{})
			if err != nil {
				return nil, nil, err
			}
			select {
			case target := <-targetReady:
				pairReady <- relayPair{source: source, target: target}
				return source, func() { _ = source.Close() }, nil
			case err := <-targetErr:
				_ = source.Close()
				return nil, nil, err
			case <-ctx.Done():
				_ = source.Close()
				return nil, nil, ctx.Err()
			}
		},
	}

	type executionResult struct {
		result executionipc.ExecResult
		err    error
	}
	resultCh := make(chan executionResult, 1)
	stdout := make(chan []byte, 1)
	go func() {
		result, err := d.execute(ctx, executionipc.Identity{ExecutionID: 11, ControlID: 12}, executionipc.ExecRequest{
			Target: targetID, Workdir: "/workspace", Argv: []string{"sleep", "60"},
		}, execDaemonTestWriter(stdout), io.Discard)
		resultCh <- executionResult{result: result, err: err}
	}()

	var pair relayPair
	select {
	case pair = <-pairReady:
	case <-ctx.Done():
		t.Fatalf("peer session was not opened: %v", ctx.Err())
	}
	defer pair.source.Close()
	defer pair.target.Close()

	incoming, err := pair.target.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if incoming.Type() != "exec" {
		t.Fatalf("inner Mux stream type = %q, want exec", incoming.Type())
	}
	var endToEndOpen protocol.EndToEndOpen
	if err := proto.Unmarshal(incoming.Params(), &endToEndOpen); err != nil {
		t.Fatal(err)
	}
	if endToEndOpen.GetReference() == "" {
		t.Fatalf("inner exec OPEN has no operation reference: %v", &endToEndOpen)
	}
	var open protocol.ExecOpen
	if err := proto.Unmarshal(endToEndOpen.GetParams(), &open); err != nil {
		t.Fatal(err)
	}
	if open.GetStart() == nil {
		t.Fatalf("inner exec OPEN params = %v", &open)
	}
	if err := incoming.Accept(nil); err != nil {
		t.Fatal(err)
	}

	// A packet delivered back to the source proves it received the OPEN_ACK and started the exec exchange.
	packet, err := proto.Marshal(&protocol.ExecPacket{Body: &protocol.ExecPacket_Stdout{Stdout: []byte("ready")}})
	if err != nil {
		t.Fatal(err)
	}
	if err := writeExecTestPacket(incoming, packet); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-stdout:
		if string(got) != "ready" {
			t.Fatalf("source stdout = %q, want ready", got)
		}
	case <-ctx.Done():
		t.Fatalf("source did not receive accepted exec output: %v", ctx.Err())
	}

	cancel()
	select {
	case got := <-resultCh:
		if got.err == nil {
			t.Fatalf("cancelled exec returned success: %+v", got.result)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("source exec did not return after cancellation")
	}
	select {
	case <-pair.source.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("source peer session remained open after cancellation")
	}
	select {
	case <-pair.target.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("target peer session remained open after source released the session")
	}

	if len(requests) != 1 {
		t.Fatalf("source execution requests = %#v; want only the initial exec start target request, with no follow-up status, exit, or relocation request", requests)
	}
	request := requests[0]
	if request.Operation != executionipc.EnvExec || len(request.Args) != 4 || request.Args[0] != "start" || !uuid.Canonical(request.Args[1]) || endToEndOpen.GetReference() != "9007199254740993" || request.Args[2] != targetID {
		t.Fatalf("source execution request = %#v; want initial start only", request)
	}
}

// Real Mux target messages and status receipts must retain their meaning through HTTP IPC to the CLI.
func TestEnvExecPreservesTargetOutcome(t *testing.T) {
	const targetID = "333"
	for _, test := range []struct {
		name  string
		state protocol.ExecOutcome_State
		cut   bool
		want  string
	}{
		{"terminated", protocol.ExecOutcome_TERMINATED, false, "was terminated without an exit code"},
		{"reconciled termination", protocol.ExecOutcome_TERMINATED, true, "was terminated without an exit code"},
		{"not started", protocol.ExecOutcome_NOT_STARTED, false, "was not started"},
		{"unknown after cut", protocol.ExecOutcome_UNKNOWN, true, "outcome is unknown"},
		{"exited without code", protocol.ExecOutcome_EXITED, false, "exited without an exit code"},
	} {
		t.Run(test.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			operations := make(chan string, 1)
			peerDone := make(chan error, 1)
			released := make(chan struct{})
			d := execDaemon{
				forward: func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
					switch request.Args[0] {
					case "start":
						operations <- "9007199254740993"
						return json.RawMessage(`{"operationId":"9007199254740993","target":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`), nil
					case "status":
						if test.cut {
							return json.Marshal(envOutcome{OperationID: "9007199254740993", Status: test.state.String()})
						}
					}
					return nil, fmt.Errorf("unexpected exec control request %v", request.Args)
				},
				openPeer: func(admission context.Context, _ transport.PeerTarget) (*mux.Session, func(), error) {
					left, right := net.Pipe()
					go func() {
						peerDone <- serveExecTestOutcome(t, ctx, right, test.state, test.cut)
					}()
					session, err := mux.Dial(admission, left, mux.Config{})
					if err != nil {
						return nil, nil, err
					}
					// PeerSession release returns a lease, not ownership of the carrier.
					cleanupExecTestSession(t, session)
					return session, func() { close(released) }, nil
				},
			}
			registry := new(executionipc.Registry)
			handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: 11, ControlID: 12, CWD: t.TempDir()})
			if err != nil {
				t.Fatal(err)
			}
			ipc, err := executionipc.Listen(registry, nil, d.execute)
			if err != nil {
				t.Fatal(err)
			}
			defer func() {
				if err := ipc.Close(); err != nil {
					t.Errorf("close IPC: %v", err)
				}
			}()
			t.Setenv(executionipc.AddressEnv, ipc.Addr())
			t.Setenv(executionipc.HandleEnv, handle)
			err = streamEnvExec(ctx, executionipc.ExecRequest{Target: targetID, Workdir: "/workspace", Argv: []string{"command"}}, io.Discard, io.Discard)
			select {
			case peerErr := <-peerDone:
				if peerErr != nil {
					t.Fatal(peerErr)
				}
			case <-ctx.Done():
				t.Fatal("target did not finish:", ctx.Err())
			}
			select {
			case <-released:
			default:
				t.Fatal("source did not release the peer lease")
			}
			select {
			case id := <-operations:
				if err == nil || !strings.Contains(err.Error(), test.want) || !strings.Contains(err.Error(), "operationId "+id) {
					t.Fatalf("CLI result = %v, want %q with operationId %s", err, test.want, id)
				}
			default:
				t.Fatal("source did not request an exec target")
			}
		})
	}
}

func TestExecDaemonPreservesUnavailablePeerFailure(t *testing.T) {
	const targetID = "333"
	var calls []executionipc.Request
	d := execDaemon{
		forward: func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
			calls = append(calls, request)
			return json.RawMessage(`{"operationId":"9007199254740993","target":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`), nil
		},
		openPeer: func(context.Context, transport.PeerTarget) (*mux.Session, func(), error) {
			return nil, nil, executionipc.ErrUnavailable
		},
	}
	result, err := d.execute(context.Background(), executionipc.Identity{ExecutionID: 11, ControlID: 12}, executionipc.ExecRequest{
		Target: targetID, Workdir: "/workspace", Argv: []string{"command"},
	}, io.Discard, io.Discard)
	if !errors.Is(err, executionipc.ErrUnavailable) {
		t.Fatalf("exec result = %+v, error = %v; want ErrUnavailable", result, err)
	}
	if result.OperationID != "" {
		t.Fatalf("unavailable exec returned an operation result: %+v", result)
	}
	if len(calls) != 2 || calls[1].Args[0] != "not-started" || calls[1].Args[1] != "9007199254740993" || len(calls[0].Args) == 0 || calls[0].Args[0] != "start" {
		t.Fatalf("exec control requests = %#v; want start then non-start evidence", calls)
	}
}

func TestExecDaemonRejectsInvalidExecStartBeforeOpeningPeer(t *testing.T) {
	const targetID = "333"
	for _, tc := range []struct {
		name string
		argv []string
	}{
		{"oversized argv", []string{"echo", strings.Repeat("a", 9*1024)}},
		{"nul byte in argv", []string{"echo", "bad\x00arg"}},
		{"invalid utf8 in argv", []string{"echo", string([]byte{0xff, 0xfe})}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			forwardCalled := false
			openPeerCalled := false
			d := execDaemon{
				forward: func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
					forwardCalled = true
					return nil, errors.New("unexpected forward")
				},
				openPeer: func(context.Context, transport.PeerTarget) (*mux.Session, func(), error) {
					openPeerCalled = true
					return nil, nil, errors.New("unexpected openPeer")
				},
			}
			_, err := d.execute(context.Background(), executionipc.Identity{ExecutionID: 11, ControlID: 12}, executionipc.ExecRequest{
				Target: targetID, Workdir: "/workspace", Argv: tc.argv,
			}, io.Discard, io.Discard)
			if !errors.Is(err, executionipc.ErrInvalidArguments) {
				t.Fatalf("error = %v; want ErrInvalidArguments", err)
			}
			if forwardCalled || openPeerCalled {
				t.Fatalf("forwardCalled=%v openPeerCalled=%v; want neither called before validation fails", forwardCalled, openPeerCalled)
			}
		})
	}
}

func cleanupExecTestSession(t *testing.T, session *mux.Session) {
	t.Cleanup(func() {
		if err := session.Close(); err != nil {
			t.Errorf("close exec session: %v", err)
		}
	})
}

func serveExecTestOutcome(t *testing.T, ctx context.Context, conn net.Conn, state protocol.ExecOutcome_State, cut bool) error {
	session, err := mux.Accept(ctx, conn, mux.Config{})
	if err != nil {
		return err
	}
	cleanupExecTestSession(t, session)
	stream, err := session.AcceptStream(ctx)
	if err != nil {
		return err
	}
	if stream.Type() != "exec" {
		return fmt.Errorf("unexpected stream %q", stream.Type())
	}
	if err := stream.Accept(nil); err != nil {
		return err
	}
	if cut {
		return session.Close()
	}
	packet, err := proto.Marshal(&protocol.ExecPacket{Body: &protocol.ExecPacket_Outcome{Outcome: &protocol.ExecOutcome{State: state}}})
	if err != nil {
		return err
	}
	if err := writeExecTestPacket(stream, packet); err != nil {
		return err
	}
	return stream.CloseWrite()
}

func writeExecTestPacket(w io.Writer, packet []byte) error {
	framed := binary.BigEndian.AppendUint32(nil, uint32(len(packet)))
	framed = append(framed, packet...)
	n, err := w.Write(framed)
	if err == nil && n != len(framed) {
		return io.ErrShortWrite
	}
	return err
}

type execDaemonTestWriter chan []byte

func (w execDaemonTestWriter) Write(p []byte) (int, error) {
	w <- append([]byte(nil), p...)
	return len(p), nil
}
