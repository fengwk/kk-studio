package protocol

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestProtocol_GoldenDecodeReencodeByteIdentical(t *testing.T) {
	const goldenDir = "../../../platform/daemon-server/src/main/protocol/golden"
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
			if !bytes.Equal(original, got) {
				t.Fatalf("byte mismatch: want %x, got %x", original, got)
			}
		})
	}
	if count != 25 {
		t.Fatalf("golden sample count = %d, want 25", count)
	}
}

func TestProtocol_RawRegisterGoldenDecodeReencodeByteIdentical(t *testing.T) {
	const goldenDir = "../../../platform/daemon-server/src/main/protocol/golden/register"
	for _, tc := range []struct {
		name string
		want proto.Message
	}{
		{
			name: "register.bin",
			want: &Register{
				EnvironmentId:    "11111111-1111-4111-8111-111111111111",
				DaemonInstanceId: "22222222-2222-4222-8222-222222222222",
				Token:            "synthetic-register-token",
				ProtocolVersion:  5,
			},
		},
		{
			name: "register-ack.bin",
			want: &RegisterAck{RouteGeneration: "golden-route-generation"},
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
