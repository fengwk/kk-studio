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

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/transport"
	"google.golang.org/protobuf/proto"
)

// Cancellation after the peer admits the inner exec OPEN closes the relay without asking the source for status or exit evidence.
func TestExecDaemonCancellationAfterOpenClosesRelay(t *testing.T) {
	const targetID = "33333333-3333-4333-8333-333333333333"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	ticketData, err := json.Marshal(transport.RelayTicket{TargetEnvironmentID: targetID})
	if err != nil {
		t.Fatal(err)
	}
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
			return ticketData, nil
		},
		openRelay: func(ctx context.Context, ticket transport.RelayTicket, _ func(context.Context, string) (transport.RelayTicket, error)) (*mux.Session, error) {
			if relayOpened {
				return nil, fmt.Errorf("unexpected second relay open")
			}
			relayOpened = true
			if ticket.TargetEnvironmentID != targetID {
				return nil, fmt.Errorf("relay target = %q, want %q", ticket.TargetEnvironmentID, targetID)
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
				return nil, err
			}
			select {
			case target := <-targetReady:
				pairReady <- relayPair{source: source, target: target}
				return source, nil
			case err := <-targetErr:
				_ = source.Close()
				return nil, err
			case <-ctx.Done():
				_ = source.Close()
				return nil, ctx.Err()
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
		result, err := d.execute(ctx, executionipc.Identity{ExecutionID: "source", TurnID: "turn"}, executionipc.ExecRequest{
			Target: targetID, Workdir: "/workspace", Argv: []string{"sleep", "60"},
		}, execDaemonTestWriter(stdout), io.Discard)
		resultCh <- executionResult{result: result, err: err}
	}()

	var pair relayPair
	select {
	case pair = <-pairReady:
	case <-ctx.Done():
		t.Fatalf("relay was not opened: %v", ctx.Err())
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
	var open protocol.ExecOpen
	if err := proto.Unmarshal(incoming.Params(), &open); err != nil {
		t.Fatal(err)
	}
	if open.GetStart() == nil || open.GetOperationId() == "" {
		t.Fatalf("inner exec OPEN = %v", &open)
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
		t.Fatal("source relay session remained open after cancellation")
	}
	select {
	case <-pair.target.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("peer relay session remained open after source closed the relay")
	}

	if len(requests) != 1 {
		t.Fatalf("source execution requests = %#v; want only the initial exec start ticket request, with no follow-up status, exit, or re-sign request", requests)
	}
	request := requests[0]
	if request.Operation != executionipc.EnvExec || len(request.Args) != 4 || request.Args[0] != "start" || request.Args[1] != open.GetOperationId() || request.Args[2] != targetID {
		t.Fatalf("source execution request = %#v; want initial start only", request)
	}
}

// Real Mux target messages and status receipts must retain their meaning through HTTP IPC to the CLI.
func TestEnvExecPreservesTargetOutcome(t *testing.T) {
	const targetID = "33333333-3333-4333-8333-333333333333"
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
			d := execDaemon{
				forward: func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
					switch request.Args[0] {
					case "start":
						operations <- request.Args[1]
						return json.Marshal(transport.RelayTicket{TargetEnvironmentID: targetID})
					case "status":
						if test.cut {
							return json.Marshal(envOutcome{Status: test.state.String()})
						}
					}
					return nil, fmt.Errorf("unexpected exec control request %v", request.Args)
				},
				openRelay: func(admission context.Context, _ transport.RelayTicket, _ func(context.Context, string) (transport.RelayTicket, error)) (*mux.Session, error) {
					left, right := net.Pipe()
					go func() {
						peerDone <- serveExecTestOutcome(ctx, right, test.state, test.cut)
					}()
					return mux.Dial(admission, left, mux.Config{})
				},
			}
			registry := new(executionipc.Registry)
			handle, err := registry.Issue(executionipc.Identity{ExecutionID: "execution", TurnID: "turn", CWD: t.TempDir()}, executionipc.EnvExec)
			if err != nil {
				t.Fatal(err)
			}
			ipc, err := executionipc.Listen(registry, nil, d.execute)
			if err != nil {
				t.Fatal(err)
			}
			defer ipc.Close()
			t.Setenv(executionipc.AddressEnv, ipc.Addr())
			t.Setenv(executionipc.HandleEnv, handle)
			err = runEnvExec(ctx, []string{"--env", targetID, "--workdir", "/workspace", "--", "command"}, io.Discard, io.Discard)
			select {
			case peerErr := <-peerDone:
				if peerErr != nil {
					t.Fatal(peerErr)
				}
			case <-ctx.Done():
				t.Fatal("target did not finish:", ctx.Err())
			}
			select {
			case id := <-operations:
				if err == nil || !strings.Contains(err.Error(), test.want) || !strings.Contains(err.Error(), "operationId "+id) {
					t.Fatalf("CLI result = %v, want %q with operationId %s", err, test.want, id)
				}
			default:
				t.Fatal("source did not request a start ticket")
			}
		})
	}
}

func serveExecTestOutcome(ctx context.Context, conn net.Conn, state protocol.ExecOutcome_State, cut bool) error {
	session, err := mux.Accept(ctx, conn, mux.Config{})
	if err != nil {
		return err
	}
	defer session.Close()
	stream, err := session.AcceptStream(ctx)
	if err != nil {
		return err
	}
	if stream.Type() != "exec" {
		return fmt.Errorf("unexpected stream %q", stream.Type())
	}
	if err := stream.Accept(nil); err != nil || cut {
		return err
	}
	packet, err := proto.Marshal(&protocol.ExecPacket{Body: &protocol.ExecPacket_Outcome{Outcome: &protocol.ExecOutcome{State: state}}})
	if err != nil {
		return err
	}
	// The source closes the carrier as soon as it reads the terminal packet. That close
	// can end the session before this write observes its own completion, so a write
	// failure caused by the source's EOF is expected; the CLI assertion proves delivery.
	if err := writeExecTestPacket(stream, packet); err != nil && (!errors.Is(err, io.EOF) || !errors.Is(session.Err(), io.EOF)) {
		return err
	}
	// A trailing FIN would race the same close and is not needed to deliver the outcome.
	select {
	case <-session.Done():
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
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
