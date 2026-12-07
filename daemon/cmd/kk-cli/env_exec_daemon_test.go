package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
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
	framed := make([]byte, 4+len(packet))
	binary.BigEndian.PutUint32(framed, uint32(len(packet)))
	copy(framed[4:], packet)
	if n, err := incoming.Write(framed); err != nil || n != len(framed) {
		t.Fatalf("write exec output = %d bytes, %v", n, err)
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

type execDaemonTestWriter chan []byte

func (w execDaemonTestWriter) Write(p []byte) (int, error) {
	w <- append([]byte(nil), p...)
	return len(p), nil
}
