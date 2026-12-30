package transport

import (
	"context"
	"errors"
	"net"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

func largeErrorEnvelope(tag string) *protocol.Envelope {
	msg := tag + ":" + strings.Repeat("x", 4000-len(tag)-1)
	return &protocol.Envelope{
		MessageType:   protocol.MessageType_ERROR,
		EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload:       &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String(msg)}},
	}
}

func runtimeStatusSampleEnvelope(revision int64) *protocol.Envelope {
	return &protocol.Envelope{
		MessageType:   protocol.MessageType_RUNTIME_STATUS,
		EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &protocol.Envelope_RuntimeStatus{RuntimeStatus: &protocol.RuntimeStatus{
			RuntimeStatus: &protocol.RuntimeSnapshot{
				Revision: proto.Int64(revision),
				Status:   &protocol.RuntimeBody{DaemonVersion: proto.String("1.0.0")},
			},
		}},
	}
}

// fillControlWindow writes valid management ERROR envelopes until just under
// the 256 KiB mux stream window so the next 4 KiB frame blocks mid-write.
func fillControlWindow(t *testing.T, ctx context.Context, conn *ControlConnection) int {
	t.Helper()
	const streamWindow = 256 << 10
	frameSize := 4 + proto.Size(largeErrorEnvelope("prefill"))
	prefillFrames := streamWindow / frameSize
	if streamWindow%frameSize <= 4 {
		t.Fatal("fixture must leave room for the length prefix and part of the payload")
	}
	for i := range prefillFrames {
		if err := conn.SendManagement(ctx, largeErrorEnvelope("prefill")); err != nil {
			t.Fatalf("prefill frame %d failed: %v", i, err)
		}
	}
	return prefillFrames
}

func TestControlStreamLocalCancelDoesNotResetSharedStream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	daemon, studio := p2pTestMuxPair(t, ctx)
	defer daemon.Close()
	defer studio.Close()
	out, in := p2pTestControlPair(t, ctx, daemon, studio)

	connCtx, cancelConn := context.WithCancel(ctx)
	defer cancelConn()
	ready := make(chan struct{})
	close(ready)
	conn := &ControlConnection{
		ctx:           connCtx,
		session:       daemon,
		control:       out,
		ready:         ready,
		environmentID: productionEnvironmentID,
		generation:    uuid.New(),
	}

	prefilled := fillControlWindow(t, ctx, conn)

	// Start a send that will block mid-frame under stream flow control, using a short caller context.
	blockedEnvelope := largeErrorEnvelope("blocked-short-ctx")
	shortCtx, stopShort := context.WithTimeout(ctx, 60*time.Millisecond)
	defer stopShort()
	firstDone := make(chan error, 1)
	go func() {
		firstDone <- conn.SendManagement(shortCtx, blockedEnvelope)
	}()

	// Wait until the first writer's short context expires; it must return DeadlineExceeded
	// promptly without resetting the shared control stream.
	select {
	case err := <-firstDone:
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("first send error = %v; want DeadlineExceeded", err)
		}
	case <-ctx.Done():
		t.Fatal("first send did not return promptly at caller deadline")
	}

	// The local caller timeout must NOT have reset the shared control stream.
	if err := out.Context().Err(); err != nil {
		t.Fatalf("shared control stream was reset after local caller timeout: %v", err)
	}

	// A concurrent P2P signal whose upgradeCtx expires while waiting for write ownership
	// must return its own context error without resetting c.control.
	upgradeCtx, cancelUpgrade := context.WithTimeout(ctx, 30*time.Millisecond)
	defer cancelUpgrade()
	p2pErr := conn.sendP2PSignal(upgradeCtx, &protocol.P2PSignal{
		SignalId:         uuid.New(),
		EnvironmentId:    proto.Int64(productionEnvironmentID),
		DaemonInstanceId: uuid.New(),
		Description:      &protocol.P2PSignal_Offer{Offer: "offer-sdp"},
	})
	if !errors.Is(p2pErr, context.DeadlineExceeded) {
		t.Fatalf("blocked waiter P2P signal error = %v; want context.DeadlineExceeded", p2pErr)
	}
	if err := out.Context().Err(); err != nil {
		t.Fatalf("shared control stream was reset after waiting caller timeout: %v", err)
	}

	// Drain all prefilled frames plus the blocked frame from the peer reader.
	for i := range prefilled {
		got := readTestEnvelope(t, in)
		if got.GetMessageType() != protocol.MessageType_ERROR {
			t.Fatalf("prefill frame %d type = %v", i, got.GetMessageType())
		}
	}
	gotBlocked := readTestEnvelope(t, in)
	if !proto.Equal(gotBlocked, blockedEnvelope) {
		t.Fatalf("blocked frame corrupted or lost: got %q, want %q", gotBlocked.GetError().GetMessage()[:24], blockedEnvelope.GetError().GetMessage()[:24])
	}

	// Subsequent writes on the shared control stream must still succeed cleanly.
	followUp := largeErrorEnvelope("after-backpressure")
	if err := conn.SendManagement(ctx, followUp); err != nil {
		t.Fatalf("subsequent SendManagement failed: %v", err)
	}
	if got := readTestEnvelope(t, in); !proto.Equal(got, followUp) {
		t.Fatalf("follow-up frame mismatch")
	}
}

func TestConfirmManagedControlIsolatesCancelAndSerializesWaitPeerRead(t *testing.T) {
	t.Run("WaitPeerRead timeout keeps control stream healthy and serializes concurrent writes", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()

			left, right := net.Pipe()
			pipe := &flowPipe{Conn: left}
			daemon, studio := relayTestOuter(t, ctx, pipe, right)
			defer daemon.Close()
			defer studio.Close()
			out, in := p2pTestControlPair(t, ctx, daemon, studio)

			connCtx, cancelConn := context.WithCancel(ctx)
			defer cancelConn()
			ready := make(chan struct{})
			close(ready)
			gen := uuid.New()
			conn := &ControlConnection{
				ctx:           connCtx,
				session:       daemon,
				control:       out,
				ready:         ready,
				environmentID: productionEnvironmentID,
				generation:    gen,
			}

			// Peer does NOT read yet: ConfirmManagedControl writes the small sample and blocks in WaitPeerRead.
			probeCtx, cancelProbe := context.WithTimeout(ctx, 180*time.Millisecond)
			defer cancelProbe()
			sample1 := runtimeStatusSampleEnvelope(1)
			probeDone := make(chan error, 1)
			go func() {
				_, err := conn.ConfirmManagedControl(probeCtx, sample1)
				probeDone <- err
			}()

			if n := pipe.takeData(t, in); n != 4+proto.Size(sample1) || len(conn.controlWrite.ch) != 0 || len(probeDone) != 0 {
				t.Fatalf("probe not holding write lock after sample: DATA=%d", n)
			}

			// While WaitPeerRead is in progress, a concurrent SendManagement with a shorter deadline
			// must remain serialized behind controlWrite and time out cleanly without writing or resetting.
			blockedSendCtx, cancelBlocked := context.WithTimeout(ctx, 40*time.Millisecond)
			defer cancelBlocked()
			if err := conn.SendManagement(blockedSendCtx, largeErrorEnvelope("must-wait")); !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("concurrent SendManagement during WaitPeerRead = %v; want DeadlineExceeded (serialization violated)", err)
			}

			// Wait for ConfirmManagedControl's WaitPeerRead to time out.
			select {
			case err := <-probeDone:
				if !errors.Is(err, context.DeadlineExceeded) {
					t.Fatalf("ConfirmManagedControl timeout = %v; want DeadlineExceeded", err)
				}
			case <-ctx.Done():
				t.Fatal("ConfirmManagedControl did not return on timeout")
			}
			if err := out.Context().Err(); err != nil {
				t.Fatalf("control stream reset after WaitPeerRead timeout: %v", err)
			}

			// Now subsequent writes and peer reads must succeed with exact ordering.
			followUp := largeErrorEnvelope("after-probe-timeout")
			if err := conn.SendManagement(ctx, followUp); err != nil {
				t.Fatalf("SendManagement after probe timeout failed: %v", err)
			}
			if got := readTestEnvelope(t, in); !proto.Equal(got, sample1) {
				t.Fatalf("first received envelope = %v; want sample1", got.GetMessageType())
			}
			if got := readTestEnvelope(t, in); !proto.Equal(got, followUp) {
				t.Fatalf("second received envelope mismatch")
			}

			// With an active peer reader, a new ConfirmManagedControl succeeds and returns generation.
			sample2 := runtimeStatusSampleEnvelope(2)
			readDone := make(chan *protocol.Envelope, 1)
			go func() {
				readDone <- readTestEnvelope(t, in)
			}()
			gotGen, err := conn.ConfirmManagedControl(ctx, sample2)
			if err != nil || gotGen != gen {
				t.Fatalf("ConfirmManagedControl = %q, %v; want %q, nil", gotGen, err, gen)
			}
			if got := <-readDone; !proto.Equal(got, sample2) {
				t.Fatalf("confirmed sample mismatch")
			}
		})
	})

	t.Run("backpressure during probe write does not reset control stream", func(t *testing.T) {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()

		daemon, studio := p2pTestMuxPair(t, ctx)
		defer daemon.Close()
		defer studio.Close()
		out, in := p2pTestControlPair(t, ctx, daemon, studio)

		connCtx, cancelConn := context.WithCancel(ctx)
		defer cancelConn()
		ready := make(chan struct{})
		close(ready)
		conn := &ControlConnection{
			ctx:           connCtx,
			session:       daemon,
			control:       out,
			ready:         ready,
			environmentID: productionEnvironmentID,
			generation:    uuid.New(),
		}

		// Completely fill almost the entire 256 KiB stream send window (leaving ~20 bytes)
		// so ConfirmManagedControl's RUNTIME_STATUS frame (~70 bytes) blocks mid-WriteFrame.
		const streamWindow = 262144
		prefilled := 0
		usedBytes := 0
		for {
			env := largeErrorEnvelope("prefill")
			raw, err := protocol.MarshalEnvelope(env)
			if err != nil {
				t.Fatal(err)
			}
			frameBytes := 4 + len(raw)
			if usedBytes+frameBytes >= streamWindow {
				break
			}
			if err := conn.SendManagement(ctx, env); err != nil {
				t.Fatalf("prefill frame %d failed: %v", prefilled, err)
			}
			usedBytes += frameBytes
			prefilled++
		}
		// Add one tailored ERROR frame leaving ~20 bytes of credit (< RUNTIME_STATUS frame size).
		sample := runtimeStatusSampleEnvelope(9)
		sampleRaw, err := protocol.MarshalEnvelope(sample)
		if err != nil {
			t.Fatal(err)
		}
		if remaining := streamWindow - usedBytes; remaining >= 4+len(sampleRaw) {
			overheadEnv := &protocol.Envelope{
				MessageType:   protocol.MessageType_ERROR,
				EnvironmentId: proto.Int64(productionEnvironmentID),
				Payload:       &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("x")}},
			}
			baseRaw, err := protocol.MarshalEnvelope(overheadEnv)
			if err != nil {
				t.Fatal(err)
			}
			msgLen := remaining - (4 + len(baseRaw)) - 16
			if msgLen < 1 {
				msgLen = 1
			}
			filler := &protocol.Envelope{
				MessageType:   protocol.MessageType_ERROR,
				EnvironmentId: proto.Int64(productionEnvironmentID),
				Payload:       &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String(strings.Repeat("f", msgLen))}},
			}
			if err := conn.SendManagement(ctx, filler); err != nil {
				t.Fatalf("edge filler failed (remaining=%d msgLen=%d): %v", remaining, msgLen, err)
			}
			prefilled++
		}

		// Now window credit is ~20 bytes; ConfirmManagedControl's RUNTIME_STATUS frame must block in WriteFrame.
		probeCtx, cancelProbe := context.WithTimeout(ctx, 60*time.Millisecond)
		defer cancelProbe()
		probeDone := make(chan error, 1)
		go func() {
			_, err := conn.ConfirmManagedControl(probeCtx, sample)
			probeDone <- err
		}()

		<-probeCtx.Done()
		time.Sleep(30 * time.Millisecond)

		if err := out.Context().Err(); err != nil {
			t.Fatalf("control stream reset when probeCtx expired during WriteFrame: %v", err)
		}

		// Peer drains prefilled frames and the status sample.
		for range prefilled {
			readTestEnvelope(t, in)
		}
		if got := readTestEnvelope(t, in); !proto.Equal(got, sample) {
			t.Fatalf("status sample corrupted after backpressure")
		}
		select {
		case err := <-probeDone:
			if !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("probe after expired WaitPeerRead = %v; want DeadlineExceeded", err)
			}
		case <-ctx.Done():
			t.Fatal("ConfirmManagedControl did not complete after backpressure cleared")
		}
		if err := out.Context().Err(); err != nil {
			t.Fatalf("control stream reset after probe completed: %v", err)
		}
		after := largeErrorEnvelope("still-healthy")
		if err := conn.SendManagement(ctx, after); err != nil {
			t.Fatalf("SendManagement after probe backpressure failed: %v", err)
		}
		if got := readTestEnvelope(t, in); !proto.Equal(got, after) {
			t.Fatalf("follow-up envelope mismatch")
		}
	})
}

func TestControlStreamConnectionCancelTerminatesBlockedWrite(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	daemon, studio := p2pTestMuxPair(t, ctx)
	defer daemon.Close()
	defer studio.Close()
	out, _ := p2pTestControlPair(t, ctx, daemon, studio)

	connCtx, cancelConn := context.WithCancel(ctx)
	conn := &ControlConnection{
		ctx:           connCtx,
		session:       daemon,
		control:       out,
		environmentID: productionEnvironmentID,
	}
	fillControlWindow(t, ctx, conn)

	done := make(chan error, 1)
	go func() {
		done <- conn.SendManagement(ctx, largeErrorEnvelope("blocked-until-conn-cancel"))
	}()
	time.Sleep(40 * time.Millisecond)
	cancelConn()

	select {
	case err := <-done:
		if err == nil {
			t.Fatal("blocked SendManagement unexpectedly succeeded after connection cancel")
		}
	case <-ctx.Done():
		t.Fatal("blocked SendManagement did not unblock on connection cancel")
	}
	if out.Context().Err() == nil {
		t.Fatal("expected control stream to be reset on connection cancel")
	}
}

func TestCapabilitiesStreamLocalCancelDoesNotResetOnSendBusiness(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	entries := []*protocol.CapabilityDescriptor{{Name: "fs.read", Version: 1}}
	connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries)
	}})
	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	readTestEnvelope(t, control)
	peer := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, peer, []string{"fs.read"}, false)

	failedEnvelope := func(tag string) *protocol.Envelope {
		msg := tag + ":" + strings.Repeat("b", 4000-len(tag)-1)
		return &protocol.Envelope{
			MessageType:   protocol.MessageType_FAILED,
			EnvironmentId: proto.Int64(productionEnvironmentID),
			InvocationId:  proto.String(uuid.New()),
			Payload:       &protocol.Envelope_Failed{Failed: &protocol.Failed{Message: proto.String(msg)}},
		}
	}

	const prefillFrames = 64
	for i := range prefillFrames {
		if err := connection.SendBusiness(ctx, failedEnvelope("prefill")); err != nil {
			t.Fatalf("prefill business frame %d failed: %v", i, err)
		}
	}

	blocked := failedEnvelope("blocked-business")
	shortCtx, stopShort := context.WithTimeout(ctx, 60*time.Millisecond)
	defer stopShort()
	firstDone := make(chan error, 1)
	go func() {
		firstDone <- connection.SendBusiness(shortCtx, blocked)
	}()

	select {
	case err := <-firstDone:
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("first SendBusiness error = %v; want DeadlineExceeded", err)
		}
	case <-ctx.Done():
		t.Fatal("first SendBusiness did not return promptly at caller deadline")
	}

	if err := peer.Context().Err(); err != nil {
		t.Fatalf("capabilities stream was reset after local SendBusiness timeout: %v", err)
	}

	// Concurrent SendBusiness with a short timeout waiting for the write lock must time out without resetting.
	waiterCtx, stopWaiter := context.WithTimeout(ctx, 30*time.Millisecond)
	defer stopWaiter()
	if err := connection.SendBusiness(waiterCtx, failedEnvelope("waiter")); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("waiting SendBusiness error = %v; want DeadlineExceeded", err)
	}
	if err := peer.Context().Err(); err != nil {
		t.Fatalf("capabilities stream was reset after waiting SendBusiness timeout: %v", err)
	}

	for range prefillFrames {
		readTestEnvelope(t, peer)
	}
	if got := readTestEnvelope(t, peer); !proto.Equal(got, blocked) {
		t.Fatalf("blocked business frame corrupted")
	}

	followUp := failedEnvelope("after-backpressure")
	if err := connection.SendBusiness(ctx, followUp); err != nil {
		t.Fatalf("subsequent SendBusiness failed: %v", err)
	}
	if got := readTestEnvelope(t, peer); !proto.Equal(got, followUp) {
		t.Fatalf("follow-up business frame mismatch")
	}
}

func TestControlStreamConnectionWriteTimeoutTerminatesWedgedStream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	daemon, studio := p2pTestMuxPair(t, ctx)
	defer daemon.Close()
	defer studio.Close()
	out, _ := p2pTestControlPair(t, ctx, daemon, studio)

	connCtx, cancelConn := context.WithCancel(ctx)
	defer cancelConn()
	conn := &ControlConnection{
		ctx:           connCtx,
		session:       daemon,
		control:       out,
		environmentID: productionEnvironmentID,
		writeTimeout:  120 * time.Millisecond,
	}
	fillControlWindow(t, ctx, conn)

	// Peer never reads; connection-level write timeout must fire and reset the wedged stream.
	err := conn.SendManagement(ctx, largeErrorEnvelope("wedged"))
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("wedged SendManagement error = %v; want DeadlineExceeded", err)
	}
	if out.Context().Err() == nil {
		t.Fatal("wedged control stream was not reset after connection write timeout")
	}
}

func TestOperationReceiptReplyLocalTimeoutKeepsCapabilitiesStreamAlive(t *testing.T) {
	synctest.Test(t, testReceiptTimeout)
}

func testReceiptTimeout(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	execTarget := NewExecTarget(nil)
	entries := []*protocol.CapabilityDescriptor{{Name: "exec", Version: 1}, {Name: "fs.read", Version: 1}}
	entered, returned := make(chan struct{}, 2), make(chan error, 2)
	connection, studio, control, pipe := flowPeer(t, ctx, DialConfig{Register: func(c *ControlConnection) []capability.Registration {
		handle := c.OperationReceiptHandler(execTarget, nil)
		return registrationsForCapabilities(entries, capability.Registration{
			Name: "exec", Version: 1,
			Messages: []protocol.MessageType{protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY},
			Receipts: []protocol.EnvOperationKey_Kind{protocol.EnvOperationKey_EXEC},
			Receive: map[protocol.MessageType]capability.MessageHandler{
				protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY: func(ctx context.Context, e *protocol.Envelope) error {
					entered <- struct{}{}
					err := handle(ctx, e)
					returned <- err
					return err
				},
			},
		})
	}})
	connection.receiptReplyTimeout = 60 * time.Millisecond
	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	readTestEnvelope(t, control)
	peer := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, peer, []string{"exec", "fs.read"}, false)

	failedEnvelope := func(tag string) *protocol.Envelope {
		msg := tag + ":" + strings.Repeat("r", 4000-len(tag)-1)
		return &protocol.Envelope{
			MessageType:   protocol.MessageType_FAILED,
			EnvironmentId: proto.Int64(productionEnvironmentID),
			InvocationId:  proto.String(uuid.New()),
			Payload:       &protocol.Envelope_Failed{Failed: &protocol.Failed{Message: proto.String(msg)}},
		}
	}

	// Fill capabilities stream send window and hold h.writeMu with a blocked SendBusiness.
	pipe.takeData(t, peer)
	frameSize := 4 + proto.Size(failedEnvelope("prefill"))
	prefill := make([]*protocol.Envelope, (256<<10)/frameSize)
	for i := range prefill {
		prefill[i] = failedEnvelope("prefill")
		if err := connection.SendBusiness(ctx, prefill[i]); err != nil {
			t.Fatalf("prefill %d: %v", i, err)
		}
	}
	blocked := failedEnvelope("holding-write-lock")
	holdDone := make(chan error, 1)
	go func() {
		holdDone <- connection.SendBusiness(ctx, blocked)
	}()
	if n := pipe.takeData(t, peer); n != 256<<10 || len(holdDone) != 0 {
		t.Fatalf("business send not blocked at window: DATA=%d", n)
	}

	// Send an ENV_OPERATION_RECEIPT_QUERY while h.writeMu is held; its 60ms local reply timeout
	// expires in Stage 1 without resetting the capabilities stream!
	envID := productionEnvironmentID
	query := &protocol.EnvOperationReceiptQuery{
		RequestId: uuid.New(),
		Operations: []*protocol.EnvOperationKey{{
			Kind:              protocol.EnvOperationKey_EXEC,
			OperationId:       nextNumericTestID(),
			SourceExecutionId: nextNumericTestID(),
			ControlId:         nextNumericTestID(),
		}},
	}
	encodedQuery, err := protocol.MarshalEnvelope(&protocol.Envelope{
		MessageType:   protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY,
		EnvironmentId: &envID,
		Payload:       &protocol.Envelope_EnvOperationReceiptQuery{EnvOperationReceiptQuery: query},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(peer, encodedQuery); err != nil {
		t.Fatal(err)
	}

	synctest.Wait()
	if len(entered) != 1 || len(returned) != 0 {
		t.Fatal("receipt handler not blocked behind business write")
	}
	start := time.Now()
	select {
	case err := <-returned:
		if err != nil || time.Since(start) != connection.receiptReplyTimeout || len(holdDone) != 0 {
			t.Fatalf("receipt handler returned after %v: %v", time.Since(start), err)
		}
	case <-ctx.Done():
		t.Fatal("receipt handler did not time out locally")
	}
	if err := peer.Context().Err(); err != nil {
		t.Fatalf("capabilities stream was reset after receipt reply local timeout: %v", err)
	}

	// Drain all prefilled frames plus the held frame.
	for i, want := range prefill {
		if !proto.Equal(readTestEnvelope(t, peer), want) {
			t.Fatalf("prefill frame %d mismatch", i)
		}
	}
	if got := readTestEnvelope(t, peer); !proto.Equal(got, blocked) {
		t.Fatalf("blocked business frame mismatch")
	}
	if err := <-holdDone; err != nil {
		t.Fatalf("blocked SendBusiness failed: %v", err)
	}

	// Capabilities stream must still accept and answer a subsequent receipt query cleanly!
	query2 := &protocol.EnvOperationReceiptQuery{
		RequestId: uuid.New(),
		Operations: []*protocol.EnvOperationKey{{
			Kind:              protocol.EnvOperationKey_EXEC,
			OperationId:       nextNumericTestID(),
			SourceExecutionId: nextNumericTestID(),
			ControlId:         nextNumericTestID(),
		}},
	}
	encodedQuery2, err := protocol.MarshalEnvelope(&protocol.Envelope{
		MessageType:   protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY,
		EnvironmentId: &envID,
		Payload:       &protocol.Envelope_EnvOperationReceiptQuery{EnvOperationReceiptQuery: query2},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(peer, encodedQuery2); err != nil {
		t.Fatal(err)
	}
	reply := readTestEnvelope(t, peer)
	if reply.GetMessageType() != protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT || reply.GetEnvOperationReceiptResult().GetRequestId() != query2.RequestId {
		t.Fatalf("subsequent receipt reply = %v; want result for %s", reply.GetMessageType(), query2.RequestId)
	}
}
