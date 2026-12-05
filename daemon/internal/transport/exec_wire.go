package transport

import (
	"encoding/binary"
	"errors"
	"io"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const (
	execStreamType  = "exec"
	execPriority    = 2
	execMaxOpen     = 8 << 10
	execOutputChunk = 8 << 10
	execMaxPacket   = execOutputChunk + 32
)

var errExecWire = errors.New("invalid exec stream message")

func readExecPacket(r io.Reader) (*protocol.ExecPacket, error) {
	var header [4]byte
	if _, err := io.ReadFull(r, header[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(header[:])
	if n == 0 || n > execMaxPacket {
		return nil, errExecWire
	}
	data := make([]byte, n)
	if _, err := io.ReadFull(r, data); err != nil {
		return nil, err
	}
	p := new(protocol.ExecPacket)
	if proto.Unmarshal(data, p) != nil || len(p.ProtoReflect().GetUnknown()) != 0 || p.Body == nil {
		return nil, errExecWire
	}
	return p, nil
}

func writeExecPacket(w io.Writer, p *protocol.ExecPacket) error {
	n := proto.Size(p)
	if n == 0 || n > execMaxPacket {
		return errExecWire
	}
	frame, err := proto.MarshalOptions{}.MarshalAppend(make([]byte, 4, 4+n), p)
	if err != nil {
		return err
	}
	binary.BigEndian.PutUint32(frame, uint32(len(frame)-4))
	written, err := w.Write(frame)
	if err == nil && written != len(frame) {
		return io.ErrShortWrite
	}
	return err
}

func validExecOutcome(result *protocol.ExecOutcome) bool {
	if result == nil || len(result.ProtoReflect().GetUnknown()) != 0 {
		return false
	}
	switch result.State {
	case protocol.ExecOutcome_RUNNING:
		return result.ExitCode == nil && !result.ExitConfirmed
	case protocol.ExecOutcome_EXITED:
		return result.ExitCode != nil && result.ExitConfirmed
	case protocol.ExecOutcome_UNKNOWN:
		return result.ExitCode == nil
	default:
		return false
	}
}
