package transport

import (
	"encoding/json"
	"strconv"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

var numericTestSequence atomic.Int64

func nextNumericTestID() int64 { return 1<<53 + numericTestSequence.Add(1) }

func decimalReference(n int64) string { return strconv.FormatInt(n, 10) }

func TestPeerTargetRequiresCanonicalDecimalJSON(t *testing.T) {
	var target PeerTarget
	if err := json.Unmarshal([]byte(`{"environmentId":"9007199254740993","daemonInstanceId":"peer"}`), &target); err != nil || target.EnvironmentID != 9007199254740993 || target.DaemonInstanceID != "peer" {
		t.Fatalf("peer target did not round-trip exactly: %+v, %v", target, err)
	}
	for _, value := range []string{`9007199254740993`, `"09007199254740993"`, `"9223372036854775808"`} {
		if err := json.Unmarshal([]byte(`{"environmentId":`+value+`}`), &target); err == nil {
			t.Fatalf("accepted invalid environment ID %s", value)
		}
	}
}

func TestExecAdmissionRejectsNoncanonicalOperationReference(t *testing.T) {
	target := NewExecTarget(nil)
	scope, err := proto.Marshal(&protocol.ExecStreamGrant{ExecutionId: 1, ControlId: 2})
	if err != nil {
		t.Fatal(err)
	}
	if target.RecordPeerAdmission("09007199254740993", scope) {
		t.Fatal("noncanonical reference was admitted")
	}
	if !target.RecordPeerAdmission("9007199254740993", scope) {
		t.Fatal("canonical reference was not admitted")
	}
}
