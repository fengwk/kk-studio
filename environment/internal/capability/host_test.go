package capability

import (
	"context"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const capabilityTestEnvironmentID = "123e4567-e89b-12d3-a456-426614174000"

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
			EnvironmentId: proto.String(capabilityTestEnvironmentID),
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
