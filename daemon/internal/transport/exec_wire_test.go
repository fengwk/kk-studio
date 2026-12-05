package transport

import (
	"bytes"
	"encoding/hex"
	"os"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const testExecID = "77777777-7777-4777-8777-777777777777"

// Java and Go agree on the OPEN fields, framing, binary output and a nonzero exit receipt.
func TestExecWireGolden(t *testing.T) {
	data, err := os.ReadFile("../../../platform/daemon-server/src/main/protocol/golden/exec/wire.hex")
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Fields(string(data))
	vectors := []proto.Message{
		&protocol.ExecOpen{OperationId: testExecID, Request: &protocol.ExecOpen_Start{Start: &protocol.ExecStart{
			Workdir: "/x", Argv: []string{"echo", "x y"}, Stdin: []byte{0, 255},
		}}},
		&protocol.ExecOpen{OperationId: testExecID, Request: &protocol.ExecOpen_Status{Status: &protocol.ExecStatusQuery{}}},
		&protocol.ExecPacket{Body: &protocol.ExecPacket_Renew{Renew: &protocol.ExecRenew{}}},
		&protocol.ExecPacket{Body: &protocol.ExecPacket_Stdout{Stdout: []byte{0, 255}}},
		&protocol.ExecPacket{Body: &protocol.ExecPacket_Stderr{Stderr: []byte("err")}},
		&protocol.ExecPacket{Body: &protocol.ExecPacket_Outcome{Outcome: &protocol.ExecOutcome{
			State: protocol.ExecOutcome_EXITED, ExitCode: proto.Uint32(7), ExitConfirmed: true,
		}}},
	}
	if len(lines) != len(vectors) {
		t.Fatalf("golden samples = %d, want %d", len(lines), len(vectors))
	}
	for i, want := range vectors {
		golden, err := hex.DecodeString(lines[i])
		if err != nil {
			t.Fatal(err)
		}
		var encoded []byte
		switch message := want.(type) {
		case *protocol.ExecOpen:
			got := new(protocol.ExecOpen)
			if err := proto.Unmarshal(golden, got); err != nil || !proto.Equal(got, want) {
				t.Fatalf("OPEN vector %d: %v, %v", i, got, err)
			}
			encoded, err = proto.Marshal(message)
		case *protocol.ExecPacket:
			got, err := readExecPacket(bytes.NewReader(golden))
			if err != nil || !proto.Equal(got, want) {
				t.Fatalf("DATA vector %d: %v, %v", i, got, err)
			}
			var buf bytes.Buffer
			if err := writeExecPacket(&buf, message); err != nil {
				t.Fatal(err)
			}
			encoded = buf.Bytes()
		}
		if err != nil || !bytes.Equal(golden, encoded) {
			t.Fatalf("exec vector %d: got %x, want %x (%v)", i, encoded, golden, err)
		}
	}
}
