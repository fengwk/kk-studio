package capability

import (
	"context"
	"errors"
	"net"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const capabilityTestEnvironmentID = 9007199254740993

// With an int64 environment ID these payloads keep the 65th frame crossing the receive window.
const flowControlTestMessageSize = 4028

func TestHostCapabilityConfigRepliesAndKeepsStreamActive(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	studioSession, daemonSession := capabilityTestSessions(t, ctx)
	studio, err := studioSession.OpenStream(ctx, "capabilities", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	daemon, err := daemonSession.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}

	applied := "old"
	configureCalls := 0
	disabledCalls := 0
	var configuredVersion int64
	host, err := NewHost([]Registration{
		{Name: "configured", Version: 1, Configure: func(_ context.Context, version int64, payload []byte) (string, string) {
			configureCalls++
			configuredVersion = version
			if string(payload) == "bad" {
				return "VALIDATION_FAILED", "settings.value"
			}
			applied = string(payload)
			return "", ""
		}},
		{Name: "disabled", Version: 1, Configure: func(context.Context, int64, []byte) (string, string) {
			disabledCalls++
			return "", ""
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	go host.Route(ctx, daemon, capabilityTestEnvironmentID, nil, nil, nil)

	readCapabilityHandshake(t, ctx, studio, &protocol.CapabilityHandshake{})
	selection, err := proto.Marshal(&protocol.CapabilityHandshake{Body: &protocol.CapabilityHandshake_Selection{
		Selection: &protocol.CapabilitySelection{Enabled: []string{"configured"}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(studio, selection); err != nil {
		t.Fatal(err)
	}
	var appliedHandshake protocol.CapabilityHandshake
	readCapabilityHandshake(t, ctx, studio, &appliedHandshake)
	if appliedHandshake.GetApplied() == nil {
		t.Fatalf("selection response = %v, want applied", &appliedHandshake)
	}

	writeConfig := func(capability, payload string, version int64) *protocol.CapabilityConfigResult {
		t.Helper()
		request := &protocol.Envelope{
			MessageType:   protocol.MessageType_CAPABILITY_CONFIG,
			EnvironmentId: proto.Int64(capabilityTestEnvironmentID),
			Payload: &protocol.Envelope_CapabilityConfig{CapabilityConfig: &protocol.CapabilityConfig{
				Capability: capability,
				Version:    version,
				Payload:    []byte(payload),
			}},
		}
		body, err := protocol.MarshalEnvelope(request)
		if err != nil {
			t.Fatal(err)
		}
		if err := protocol.WriteFrame(studio, body); err != nil {
			t.Fatal(err)
		}
		responseBody, err := protocol.ReadFrame(studio)
		if err != nil {
			t.Fatal(err)
		}
		response, err := protocol.UnmarshalEnvelope(responseBody)
		if err != nil {
			t.Fatal(err)
		}
		if response.GetMessageType() != protocol.MessageType_CAPABILITY_CONFIG_RESULT {
			t.Fatalf("response message type = %s", response.GetMessageType())
		}
		return response.GetCapabilityConfigResult()
	}

	failed := writeConfig("configured", "bad", 17)
	if failed.GetCapability() != "configured" || failed.GetVersion() != 17 || failed.GetCode() != "VALIDATION_FAILED" || failed.GetField() != "settings.value" {
		t.Fatalf("failure result = %v", failed)
	}
	if applied != "old" {
		t.Fatalf("failed update changed prior configuration to %q", applied)
	}

	disabled := writeConfig("disabled", "value", 18)
	if disabled.GetCapability() != "disabled" || disabled.GetVersion() != 18 || disabled.GetCode() != "CAPABILITY_UNAVAILABLE" {
		t.Fatalf("disabled capability result = %v", disabled)
	}

	succeeded := writeConfig("configured", "new", 19)
	if succeeded.GetCode() != "" || succeeded.GetField() != "" || succeeded.GetVersion() != 19 {
		t.Fatalf("success result = %v", succeeded)
	}
	if applied != "new" || configureCalls != 2 || disabledCalls != 0 || configuredVersion != 19 {
		t.Fatalf("applied=%q configure calls=%d disabled calls=%d", applied, configureCalls, disabledCalls)
	}
	if err := studio.Context().Err(); err != nil {
		t.Fatalf("capability stream closed after config result: %v", err)
	}
}

func capabilityTestSessions(t *testing.T, ctx context.Context) (*mux.Session, *mux.Session) {
	t.Helper()
	studioConn, daemonConn := net.Pipe()
	studio, err := mux.Dial(ctx, studioConn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = studio.Close() })
	accepted := make(chan struct {
		session *mux.Session
		err     error
	}, 1)
	go func() {
		session, err := mux.Accept(ctx, daemonConn, mux.Config{})
		accepted <- struct {
			session *mux.Session
			err     error
		}{session, err}
	}()
	result := <-accepted
	if result.err != nil {
		t.Fatal(result.err)
	}
	t.Cleanup(func() { _ = result.session.Close() })
	return studio, result.session
}

func readCapabilityHandshake(t *testing.T, ctx context.Context, stream *mux.Stream, message *protocol.CapabilityHandshake) {
	t.Helper()
	body, err := protocol.ReadFrame(stream)
	if err != nil {
		t.Fatal(err)
	}
	if err := proto.Unmarshal(body, message); err != nil {
		t.Fatal(err)
	}
	if err := ctx.Err(); err != nil {
		t.Fatal(err)
	}
}

func TestHostSendLocalCancelDoesNotResetCapabilitiesStream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	studioSession, daemonSession := capabilityTestSessions(t, ctx)
	studio, err := studioSession.OpenStream(ctx, "capabilities", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	daemon, err := daemonSession.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}

	host, err := NewHost([]Registration{{Name: "tool", Version: 1, Tool: true}})
	if err != nil {
		t.Fatal(err)
	}
	routeCtx, cancelRoute := context.WithCancel(ctx)
	defer cancelRoute()
	go host.Route(routeCtx, daemon, capabilityTestEnvironmentID, nil, nil, nil)

	readCapabilityHandshake(t, ctx, studio, &protocol.CapabilityHandshake{})
	selection, err := proto.Marshal(&protocol.CapabilityHandshake{Body: &protocol.CapabilityHandshake_Selection{
		Selection: &protocol.CapabilitySelection{Enabled: []string{"tool"}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(studio, selection); err != nil {
		t.Fatal(err)
	}
	readCapabilityHandshake(t, ctx, studio, &protocol.CapabilityHandshake{})
	<-host.Negotiated()

	makeEnvelope := func(id, tag string) *protocol.Envelope {
		msg := tag + ":" + strings.Repeat("z", flowControlTestMessageSize-len(tag)-1)
		return &protocol.Envelope{
			MessageType:   protocol.MessageType_FAILED,
			EnvironmentId: proto.Int64(capabilityTestEnvironmentID),
			InvocationId:  proto.String(id),
			Payload:       &protocol.Envelope_Failed{Failed: &protocol.Failed{Message: proto.String(msg)}},
		}
	}

	const prefillFrames = 64
	for i := range prefillFrames {
		if err := host.Send(ctx, makeEnvelope("prefill-id", "prefill")); err != nil {
			t.Fatalf("prefill send %d failed: %v", i, err)
		}
	}

	// Next 4 KiB frame blocks mid-write on flow control; the short caller context expires mid-write.
	// A caller that expires before writing starts sends nothing, so retry until the writer is in flight.
	host.WaitWriters()
	blocked := makeEnvelope("blocked-id", "blocked")
	for writing := false; !writing; writing = len(host.writeMu.ch) == 0 {
		if err := ctx.Err(); err != nil {
			t.Fatalf("blocked Send never started writing: %v", err)
		}
		shortCtx, stopShort := context.WithTimeout(ctx, 60*time.Millisecond)
		err := host.Send(shortCtx, blocked)
		stopShort()
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("blocked Send error = %v; want DeadlineExceeded", err)
		}
	}

	if err := daemon.Context().Err(); err != nil {
		t.Fatalf("capabilities stream reset after local Send timeout: %v", err)
	}

	// Concurrent caller timing out while waiting for writeMu must return DeadlineExceeded without resetting.
	waiterCtx, stopWaiter := context.WithTimeout(ctx, 30*time.Millisecond)
	defer stopWaiter()
	if err := host.Send(waiterCtx, makeEnvelope("waiter-id", "waiter")); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("waiting Send error = %v; want DeadlineExceeded", err)
	}
	if err := daemon.Context().Err(); err != nil {
		t.Fatalf("capabilities stream reset after waiting Send timeout: %v", err)
	}

	// Peer drains all frames; blocked frame must arrive intact.
	readEnvelope := func() *protocol.Envelope {
		t.Helper()
		raw, err := protocol.ReadFrame(studio)
		if err != nil {
			t.Fatalf("ReadFrame failed: %v", err)
		}
		env, err := protocol.UnmarshalEnvelope(raw)
		if err != nil {
			t.Fatalf("UnmarshalEnvelope failed: %v", err)
		}
		return env
	}
	for range prefillFrames {
		readEnvelope()
	}
	if got := readEnvelope(); !proto.Equal(got, blocked) {
		t.Fatalf("blocked frame corrupted on capabilities stream")
	}

	followUp := makeEnvelope("after-id", "after")
	if err := host.Send(ctx, followUp); err != nil {
		t.Fatalf("subsequent Send failed: %v", err)
	}
	if got := readEnvelope(); !proto.Equal(got, followUp) {
		t.Fatalf("follow-up frame mismatch")
	}
}

func TestHostSendConnectionFailureAndWriteTimeoutTerminateStream(t *testing.T) {
	makeEnvelope := func(id string) *protocol.Envelope {
		return &protocol.Envelope{
			MessageType:   protocol.MessageType_FAILED,
			EnvironmentId: proto.Int64(capabilityTestEnvironmentID),
			InvocationId:  proto.String(id),
			Payload:       &protocol.Envelope_Failed{Failed: &protocol.Failed{Message: proto.String(strings.Repeat("w", flowControlTestMessageSize))}},
		}
	}

	startBlockedSend := func(t *testing.T, ctx context.Context, writeTimeout time.Duration) (<-chan error, *mux.Stream, context.CancelFunc) {
		t.Helper()
		studioSession, daemonSession := capabilityTestSessions(t, ctx)
		studio, err := studioSession.OpenStream(ctx, "capabilities", nil, 0)
		if err != nil {
			t.Fatal(err)
		}
		daemon, err := daemonSession.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		host, err := NewHost([]Registration{{Name: "tool", Version: 1, Tool: true}})
		if err != nil {
			t.Fatal(err)
		}
		routeCtx, cancelRoute := context.WithCancel(ctx)
		go host.Route(routeCtx, daemon, capabilityTestEnvironmentID, nil, nil, nil)
		readCapabilityHandshake(t, ctx, studio, &protocol.CapabilityHandshake{})
		selection, err := proto.Marshal(&protocol.CapabilityHandshake{Body: &protocol.CapabilityHandshake_Selection{
			Selection: &protocol.CapabilitySelection{Enabled: []string{"tool"}},
		}})
		if err != nil {
			t.Fatal(err)
		}
		if err := protocol.WriteFrame(studio, selection); err != nil {
			t.Fatal(err)
		}
		readCapabilityHandshake(t, ctx, studio, &protocol.CapabilityHandshake{})
		<-host.Negotiated()
		for i := range 64 {
			if err := host.Send(ctx, makeEnvelope("prefill")); err != nil {
				t.Fatalf("prefill %d: %v", i, err)
			}
		}
		// Only the final frame should hit the short deadline, after exhausting the receive window.
		host.WaitWriters()
		host.writeTimeout = writeTimeout
		done := make(chan error, 1)
		go func() { done <- host.Send(ctx, makeEnvelope("blocked")) }()
		synctest.Wait()
		select {
		case err := <-done:
			t.Fatalf("Send returned before timeout or cancellation: %v", err)
		default:
		}
		return done, daemon, cancelRoute
	}

	t.Run("connection-level write timeout resets wedged stream", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			const timeout = 120 * time.Millisecond
			done, daemon, cancelRoute := startBlockedSend(t, ctx, timeout)
			defer cancelRoute()
			start := time.Now()
			if err := <-done; !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("wedged Send error = %v; want DeadlineExceeded", err)
			}
			if elapsed := time.Since(start); elapsed != timeout {
				t.Fatalf("Send blocked for %v; want %v", elapsed, timeout)
			}
			if daemon.Context().Err() == nil {
				t.Fatal("wedged capabilities stream was not reset after connection write timeout")
			}
		})
	})

	t.Run("route context cancel terminates blocked write", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			done, daemon, cancelRoute := startBlockedSend(t, ctx, 0)
			cancelRoute()
			select {
			case err := <-done:
				if !errors.Is(err, context.Canceled) {
					t.Fatalf("blocked Send error = %v; want Canceled", err)
				}
			case <-ctx.Done():
				t.Fatal("blocked Send did not unblock after route cancel")
			}
			if daemon.Context().Err() == nil {
				t.Fatal("capabilities stream was not reset after route cancel")
			}
		})
	})
}
