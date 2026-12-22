package localagent

import (
	"encoding/json"
	"fmt"
	"reflect"
	"strings"
	"testing"
)

func TestV5FramesPreserveFields(t *testing.T) {
	for _, kind := range []string{"text", "thinking", "tool", "step", "job", "input", "waiting", "resumed", "compaction", "question", "ended"} {
		t.Run(kind, func(t *testing.T) {
			turn := newTurn([32]byte{}, [32]byte{})
			epoch := turn.StreamEpoch()
			raw := fmt.Sprintf(`{"type":%q,"streamEpoch":%q,"seq":2,"step":7,"callId":"call","unknown":{"nested":[1,true,"value"]},"outcome":{"kind":"completed"}}`, kind, epoch)
			session := fmt.Sprintf(`{"type":"session","streamEpoch":%q,"seq":1,"nativeSessionId":"native"}`, epoch)
			var got []byte
			err := turn.read(strings.NewReader(session+"\n"+raw+"\n"), func(e Event) {
				if e.Type == kind {
					got, _ = json.Marshal(e)
				}
			})
			if err != nil {
				t.Fatal(err)
			}
			var wantValue, gotValue any
			if err = json.Unmarshal([]byte(raw), &wantValue); err != nil {
				t.Fatal(err)
			}
			if err = json.Unmarshal(got, &gotValue); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(wantValue, gotValue) {
				t.Fatalf("fields lost: %s", got)
			}
		})
	}
}

func TestV5RejectInvalidFrames(t *testing.T) {
	for _, kind := range []string{"session", "event", "turn_ended", "compact_ended", "input_handled", "error", "unknown"} {
		t.Run(kind, func(t *testing.T) {
			turn := newTurn([32]byte{}, [32]byte{})
			epoch := turn.StreamEpoch()
			frames := fmt.Sprintf("{\"type\":\"session\",\"streamEpoch\":%q,\"seq\":1,\"nativeSessionId\":\"n\"}\n{\"type\":%q,\"streamEpoch\":%q,\"seq\":2,\"nativeSessionId\":\"n\"}\n", epoch, kind, epoch)
			if turn.read(strings.NewReader(frames), nil) == nil {
				t.Fatal("accepted invalid frame")
			}
		})
	}
}

func TestV5StopJobCapability(t *testing.T) {
	turn := newTurn([32]byte{}, [32]byte{})
	close(turn.ready)
	if _, err := turn.control(t.Context(), command{Type: "stop_job", JobID: "job"}); err != ErrUnsupported {
		t.Fatalf("expected unsupported, got %v", err)
	}
}

func TestV5FailedEventShape(t *testing.T) {
	data, err := json.Marshal(failedEvent("epoch", "bridge_failure", "exited"))
	if err != nil {
		t.Fatal(err)
	}
	var fields map[string]any
	if err = json.Unmarshal(data, &fields); err != nil {
		t.Fatal(err)
	}
	if fields["type"] != "ended" || fields["streamEpoch"] != "epoch" || fields["outcome"].(map[string]any)["kind"] != "failed" {
		t.Fatalf("invalid failure: %s", data)
	}
}
