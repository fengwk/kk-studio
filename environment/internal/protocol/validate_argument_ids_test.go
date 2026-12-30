package protocol

import (
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestCapabilityArgumentIDRepresentation(t *testing.T) {
	for _, tc := range []struct {
		capability, args string
		valid            bool
	}{
		{"agent.context", `{"skillIds":["9007199254740992","9007199254740993"]}`, true},
		{"agent.context", `{"skillIds":[9007199254740993]}`, false},
		{"agent.context", `{"skillIds":[null]}`, false},
		{"agent.context", `{"skillIds":["9223372036854775808"]}`, false},
		{"host.workspace", `{"sessionId":"9007199254740993","threadId":"9223372036854775807"}`, true},
		{"host.workspace", `{"op":"AVAILABLE"}`, true},
		{"host.workspace", `{"sessionId":"01"}`, false},
		{"host.workspace", `{"threadId":1}`, false},
		{"host.workspace", `{"threadId":null}`, false},
		{"host.workspace", `{"sessionId":"1","sessionId":"2"}`, false},
		{"fs.read", `{"sessionId":1}`, true},
	} {
		e := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{
			CapabilityId: proto.String(tc.capability), ArgumentsJson: proto.String(tc.args), TimeoutMillis: proto.Int64(0),
		}})
		if err := ValidateEnvelope(e); (err == nil) != tc.valid {
			t.Errorf("%s %s: valid=%v, got %v", tc.capability, tc.args, tc.valid, err)
		}
	}
}
