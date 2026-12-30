package protocol

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestExecutionOptionalInterop(t *testing.T) {
	control := []string{"1", "--control", "2", "--message", "M", "--key", "11111111-2222-4333-8444-555555555555"}
	if err := ValidateExecutionArguments("thread.send", control); err != nil {
		t.Fatal(err)
	}
	if err := ValidateExecutionArguments("thread.send", append(control, "--model", "model")); err == nil {
		t.Fatal("accepted --model with --control")
	}

	// ExecutionCallDispatchTest supplies the same framed corpus it checks at Java dispatch.
	if dir := os.Getenv("KK_TEST_EXECUTION_FRAMES"); dir != "" {
		data, err := os.ReadFile(filepath.Join(dir, "java.frames"))
		if err != nil {
			t.Fatal(err)
		}
		input := bytes.NewReader(data)
		var output bytes.Buffer
		for i := 1; input.Len() > 0; i++ {
			frame, err := ReadFrame(input)
			if err != nil {
				t.Fatal(err)
			}
			envelope, err := UnmarshalEnvelope(frame)
			if err != nil {
				t.Fatalf("Java frame %d: %v", i, err)
			}
			call := envelope.GetExecutionCall()
			if err := ValidateExecutionArguments(call.GetOperation(), call.GetArgs()); err != nil {
				t.Fatalf("%s: %v", call.GetOperation(), err)
			}
			encoded, err := MarshalEnvelope(envelope)
			if err != nil {
				t.Fatal(err)
			}
			if err := WriteFrame(&output, encoded); err != nil {
				t.Fatal(err)
			}
		}
		if err := os.WriteFile(filepath.Join(dir, "go.frames"), output.Bytes(), 0600); err != nil {
			t.Fatal(err)
		}
	}
}
