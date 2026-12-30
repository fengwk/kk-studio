package protocol

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

func TestProtocol_GoldenDecodeReencodeByteIdentical(t *testing.T) {
	const goldenDir = "../../../server/platform/daemon-server/src/main/protocol/golden"
	entries, err := os.ReadDir(goldenDir)
	if err != nil {
		t.Fatal(err)
	}
	count := 0
	for _, entry := range entries {
		if entry.IsDir() || filepath.Ext(entry.Name()) != ".bin" {
			continue
		}
		count++
		t.Run(entry.Name(), func(t *testing.T) {
			original, err := os.ReadFile(filepath.Join(goldenDir, entry.Name()))
			if err != nil {
				t.Fatal(err)
			}
			var envelope Envelope
			if err := proto.Unmarshal(original, &envelope); err != nil {
				t.Fatal(err)
			}
			got, err := proto.Marshal(&envelope)
			if err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(goEnvelopeGolden(t, original), got) {
				t.Fatalf("byte mismatch: want %x, got %x", original, got)
			}
		})
	}
	if count != 25 {
		t.Fatalf("current golden sample count = %d, want 25", count)
	}
}

func TestProtocol_FoundationEnvironmentConfigGolden(t *testing.T) {
	const golden = "../../../server/platform/daemon-server/src/main/protocol/golden/environment-config.bin"
	original, err := os.ReadFile(golden)
	if err != nil {
		t.Fatal(err)
	}
	var got Envelope
	if err := proto.Unmarshal(original, &got); err != nil {
		t.Fatal(err)
	}
	want := &Envelope{
		MessageType:   MessageType_ENVIRONMENT_CONFIG,
		EnvironmentId: proto.Int64(testEnvironmentID),
		Payload: &Envelope_EnvironmentConfig{EnvironmentConfig: &EnvironmentConfig{
			Version: proto.Int64(4),
			Config: &DaemonConfiguration{
				BashExecutable: proto.String("/usr/bin/bash"),
				ProxyUrl:       proto.String("http://127.0.0.1:7890"),
			},
		}},
	}
	if !proto.Equal(&got, want) {
		t.Fatalf("decoded foundation configuration = %v, want %v", &got, want)
	}
	encoded, err := proto.Marshal(&got)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(goEnvelopeGolden(t, original), encoded) {
		t.Fatalf("foundation configuration golden changed: want %x, got %x", original, encoded)
	}
}

// Freeze the Local turn envelope discriminants and the separate stream framing payloads.
func TestProtocol_LocalTurnGoldens(t *testing.T) {
	const dir = "../../../server/platform/daemon-server/src/main/protocol/golden/local-turn"
	for name, msg := range map[string]proto.Message{
		"Envelope.start": new(Envelope), "Envelope.attach-result": new(Envelope),
		"AgentTurnOpen.open": new(AgentTurnOpen), "AgentTurnEvent.exit": new(AgentTurnEvent), "AgentTurnAck.ack": new(AgentTurnAck),
	} {
		t.Run(name, func(t *testing.T) {
			body, err := os.ReadFile(filepath.Join(dir, name+".bin"))
			if err != nil {
				t.Fatal(err)
			}
			if err := proto.Unmarshal(body, msg); err != nil {
				t.Fatal(err)
			}
			if err := checkUnknown(msg.ProtoReflect()); err != nil {
				t.Fatal(err)
			}
			if envelope, ok := msg.(*Envelope); ok {
				if err := ValidateEnvelope(envelope); err != nil {
					t.Fatal(err)
				}
			}
			want := body
			switch msg := msg.(type) {
			case *Envelope:
				want = goEnvelopeGolden(t, body)
			case *AgentTurnEvent:
				want = moveGoldenIDBeforePayload(t, body, 73, 70)
				if msg.GetRunId() != 9007199254740994 {
					t.Fatal("agent turn event lost run ID")
				}
			case *AgentTurnOpen:
				if msg.GetRunId() != 9007199254740994 || msg.GetExecutionId() != 9007199254740995 {
					t.Fatal("agent turn open lost run or execution ID")
				}
			case *AgentTurnAck:
				if msg.GetRunId() != 9007199254740994 {
					t.Fatal("agent turn ack lost run ID")
				}
			}
			if got, err := proto.Marshal(msg); err != nil || !bytes.Equal(want, got) {
				t.Fatalf("golden changed: %v", err)
			}
		})
	}
}

// protoc writes by tag number, while Go marshals real oneofs after regular fields.
// Transpose only the migrated ID before its oneof and keep all other golden bytes exact.
func goEnvelopeGolden(t *testing.T, body []byte) []byte {
	t.Helper()
	return moveGoldenIDBeforePayload(t, body, 134, 4)
}

func moveGoldenIDBeforePayload(t *testing.T, body []byte, idTag, firstPayloadTag protowire.Number) []byte {
	t.Helper()
	var prefix, identity, payload []byte
	for len(body) != 0 {
		number, typ, n := protowire.ConsumeField(body)
		if n < 0 {
			t.Fatal(protowire.ParseError(n))
		}
		field := body[:n]
		switch {
		case number == idTag:
			identity = append(identity, field...)
		case number == 70 && idTag == 134: // Envelope.local_turn_control
			_, _, tagSize := protowire.ConsumeTag(field)
			if typ != protowire.BytesType {
				t.Fatal("local turn control golden has the wrong wire type")
			}
			data, _ := protowire.ConsumeBytes(field[tagSize:])
			payload = append(payload, field[:tagSize]...)
			payload = protowire.AppendBytes(payload, moveGoldenIDBeforePayload(t, data, 85, 70))
		case number >= firstPayloadTag:
			payload = append(payload, field...)
		default:
			prefix = append(prefix, field...)
		}
		body = body[n:]
	}
	return append(append(prefix, identity...), payload...)
}

func TestProtocol_RawRegisterGoldenDecodeReencodeByteIdentical(t *testing.T) {
	const goldenDir = "../../../server/platform/daemon-server/src/main/protocol/golden/register"
	for _, tc := range []struct {
		name string
		want proto.Message
	}{
		{
			name: "register.bin",
			want: &Register{
				EnvironmentId:    9007199254740993,
				DaemonInstanceId: "22222222-2222-4222-8222-222222222222",
				Token:            "synthetic-register-token",
				ProtocolVersion:  ControlProtocolVersion,
			},
		},
		{
			name: "register-ack.bin",
			want: &RegisterAck{RouteGeneration: "golden-route-generation", DeploymentId: "99999999-9999-4999-8999-999999999999"},
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			original, err := os.ReadFile(filepath.Join(goldenDir, tc.name))
			if err != nil {
				t.Fatal(err)
			}
			got := proto.Clone(tc.want)
			if err := proto.Unmarshal(original, got); err != nil {
				t.Fatal(err)
			}
			if !proto.Equal(tc.want, got) {
				t.Fatalf("decoded message = %v, want %v", got, tc.want)
			}
			encoded, err := proto.Marshal(got)
			if err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(original, encoded) {
				t.Fatalf("byte mismatch: want %x, got %x", original, encoded)
			}
		})
	}
}
