package coding

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/png"
	"io"
	"os"
	"path/filepath"
	goruntime "runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/coding/search"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

func TestG3ProcessExecSuccessAndFailureOverMaxOutputBudget(t *testing.T) {
	const defaultBudget = 16 << 20
	const spilledMidBytes = 100 << 10
	const overBudgetBytes = (17 << 20) + 123

	t.Run("success-inline-10KiB", func(t *testing.T) {
		p := testProvider(t)
		payload := strings.Repeat("a", 10<<10)
		proc := &fakeProcess{
			stdout: io.NopCloser(strings.NewReader(payload)),
			stderr: io.NopCloser(strings.NewReader("")),
			wait:   func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil },
		}
		call := runtime.CapabilityCall{
			InvocationID:   "small-ok",
			Arguments:      mustJSON(map[string]any{"command": "ok", "workdir": t.TempDir()}),
			MaxOutputBytes: defaultBudget,
		}
		got, err := p.Capabilities()["process.exec"](context.Background(), call, runtime.CapabilityContext{Processes: fakeSupervisor{proc}})
		if err != nil {
			t.Fatal(err)
		}
		if got.Error || len(got.Contents) != 1 || got.Contents[0].Text != payload {
			t.Fatalf("unexpected inline result: %#v", got)
		}
		if got.Contents[0].Size != int64(len(got.Contents[0].Text)) {
			t.Fatalf("ResultContent.Size=%d want UTF-8 len=%d", got.Contents[0].Size, len(got.Contents[0].Text))
		}
	})

	for _, rawBytes := range []int{spilledMidBytes, overBudgetBytes} {
		t.Run(fmt.Sprintf("success-spilled-%d-bytes-succeeds-and-readable", rawBytes), func(t *testing.T) {
			p := testProvider(t)
			workdir := t.TempDir()
			proc := &fakeProcess{
				stdout: io.NopCloser(strings.NewReader(strings.Repeat("x", rawBytes))),
				stderr: io.NopCloser(strings.NewReader("")),
				wait:   func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil },
			}
			call := runtime.CapabilityCall{
				InvocationID:   "big-ok",
				Arguments:      mustJSON(map[string]any{"command": "big", "workdir": workdir}),
				MaxOutputBytes: defaultBudget,
			}
			got, err := p.Capabilities()["process.exec"](context.Background(), call, runtime.CapabilityContext{Processes: fakeSupervisor{proc}})
			if err != nil {
				t.Fatal(err)
			}
			if got.Error {
				t.Fatalf("successful command with spilled output was turned into error: text=%q details=%s", got.Contents[0].Text, got.Details)
			}
			var details struct {
				TextOutput struct {
					Path       string `json:"path"`
					TotalBytes int64  `json:"totalBytes"`
				} `json:"textOutput"`
				Process struct {
					Outcome  string `json:"outcome"`
					ExitCode *int   `json:"exitCode"`
				} `json:"process"`
			}
			if err := json.Unmarshal(got.Details, &details); err != nil {
				t.Fatal(err)
			}
			if details.TextOutput.Path == "" || details.TextOutput.TotalBytes != int64(rawBytes) {
				t.Fatalf("textOutput=%+v want path and totalBytes=%d", details.TextOutput, rawBytes)
			}
			if details.Process.Outcome != "EXITED" || details.Process.ExitCode == nil || *details.Process.ExitCode != 0 {
				t.Fatalf("process=%+v", details.Process)
			}
			if got.Contents[0].Size != int64(len(got.Contents[0].Text)) {
				t.Fatalf("ResultContent.Size=%d want preview UTF-8 len=%d", got.Contents[0].Size, len(got.Contents[0].Text))
			}
			// Subsequent fs.read against the spilled Temp file validates under its own call budget.
			readCall := runtime.CapabilityCall{
				InvocationID:   "read-spill",
				Arguments:      mustJSON(map[string]any{"path": details.TextOutput.Path, "offset": 1, "limit": 1}),
				MaxOutputBytes: defaultBudget,
			}
			readRes, err := p.Capabilities()["fs.read"](context.Background(), readCall, runtime.CapabilityContext{})
			if err != nil || readRes.Error || !strings.Contains(readRes.Contents[0].Text, "1|xxx") {
				t.Fatalf("read spilled output failed: res=%#v err=%v", readRes, err)
			}
		})
	}

	t.Run("failure-over-max-output-preserves-exit-and-spill", func(t *testing.T) {
		p := testProvider(t)
		proc := &fakeProcess{
			stdout: io.NopCloser(strings.NewReader(strings.Repeat("e", overBudgetBytes))),
			stderr: io.NopCloser(strings.NewReader("")),
			wait:   func(context.Context) (native.ProcessExit, error) { return testProcessExit(7), nil },
		}
		call := runtime.CapabilityCall{
			InvocationID:   "big-fail",
			Arguments:      mustJSON(map[string]any{"command": "fail", "workdir": t.TempDir()}),
			MaxOutputBytes: defaultBudget,
		}
		got, err := p.Capabilities()["process.exec"](context.Background(), call, runtime.CapabilityContext{Processes: fakeSupervisor{proc}})
		if err != nil {
			t.Fatal(err)
		}
		if !got.Error {
			t.Fatalf("failed command became non-error: %#v", got)
		}
		var details struct {
			TextOutput struct {
				Path       string `json:"path"`
				TotalBytes int64  `json:"totalBytes"`
			} `json:"textOutput"`
			Process struct {
				Outcome  string `json:"outcome"`
				ExitCode *int   `json:"exitCode"`
			} `json:"process"`
		}
		if err := json.Unmarshal(got.Details, &details); err != nil {
			t.Fatal(err)
		}
		if details.TextOutput.Path == "" || details.TextOutput.TotalBytes != overBudgetBytes {
			t.Fatalf("textOutput=%+v", details.TextOutput)
		}
		if details.Process.Outcome != "EXITED" || details.Process.ExitCode == nil || *details.Process.ExitCode != 7 {
			t.Fatalf("process=%+v", details.Process)
		}
		if !strings.Contains(got.Contents[0].Text, "[Command exited with code 7.]") {
			t.Fatalf("text=%q", got.Contents[0].Text)
		}
		if got.Contents[0].Size != int64(len(got.Contents[0].Text)) {
			t.Fatalf("ResultContent.Size=%d want preview UTF-8 len=%d", got.Contents[0].Size, len(got.Contents[0].Text))
		}
	})
}

func TestG3CaptureTruncatedAndCaptureFailedPreserveExecutionResult(t *testing.T) {
	t.Run("capture-truncated-marks-truncation-and-preserves-exit", func(t *testing.T) {
		p := testProvider(t)
		cwd := t.TempDir()
		for _, failed := range []bool{false, true} {
			cap := newOutputCapture(p.Temp, cwd, "trunc-call")
			cap.budget = 64 << 10
			payload := bytes.Repeat([]byte("t"), 100<<10)
			cap.Write(payload)
			note := ""
			if failed {
				note = "[Command exited with code 2.]"
			}
			res := cap.Finish(failed, note)
			cap.Close()
			if res.Error != failed {
				t.Fatalf("failed=%v got Error=%v", failed, res.Error)
			}
			if res.Contents[0].Size != int64(len(res.Contents[0].Text)) {
				t.Fatalf("Size=%d want len(Text)=%d", res.Contents[0].Size, len(res.Contents[0].Text))
			}
			var details struct {
				TextOutput struct {
					TotalBytes       int64  `json:"totalBytes"`
					CapturedBytes    int64  `json:"capturedBytes"`
					CaptureTruncated bool   `json:"captureTruncated"`
					CaptureFailed    bool   `json:"captureFailed"`
					Path             string `json:"path"`
				} `json:"textOutput"`
			}
			if err := json.Unmarshal(res.Details, &details); err != nil {
				t.Fatal(err)
			}
			if details.TextOutput.TotalBytes != 100<<10 || details.TextOutput.CapturedBytes != 64<<10 || !details.TextOutput.CaptureTruncated || details.TextOutput.CaptureFailed || details.TextOutput.Path == "" {
				t.Fatalf("unexpected truncated textOutput=%+v", details.TextOutput)
			}
			if !strings.Contains(res.Contents[0].Text, "Capture stopped at the local") {
				t.Fatalf("missing truncation footer in %q", res.Contents[0].Text)
			}
		}
	})

	t.Run("capture-failed-preserves-exit-status-and-preview", func(t *testing.T) {
		p := testProvider(t)
		// Point cwd at a non-directory regular file so Temp.Reserve fails when spilling.
		badCWD := filepath.Join(t.TempDir(), "not-a-dir")
		if err := os.WriteFile(badCWD, []byte("blocker"), 0o600); err != nil {
			t.Fatal(err)
		}
		for _, exitCode := range []int{0, 5} {
			cap := newOutputCapture(p.Temp, badCWD, "spill-fail")
			cap.Write(bytes.Repeat([]byte("z"), 80<<10))
			run := &processRun{ctx: context.Background(), exit: testProcessExit(exitCode)}
			res := exitResult(runtime.CapabilityCall{InvocationID: "spill-fail"}, cap, run)
			cap.Close()
			wantErr := exitCode != 0
			if res.Error != wantErr {
				t.Fatalf("exitCode=%d res.Error=%v want=%v", exitCode, res.Error, wantErr)
			}
			var details struct {
				TextOutput struct {
					TotalBytes    int64  `json:"totalBytes"`
					CaptureFailed bool   `json:"captureFailed"`
					Path          string `json:"path"`
				} `json:"textOutput"`
				Process struct {
					Outcome  string `json:"outcome"`
					ExitCode *int   `json:"exitCode"`
				} `json:"process"`
			}
			if err := json.Unmarshal(res.Details, &details); err != nil {
				t.Fatal(err)
			}
			if !details.TextOutput.CaptureFailed || details.TextOutput.Path != "" || details.TextOutput.TotalBytes != 80<<10 {
				t.Fatalf("textOutput=%+v", details.TextOutput)
			}
			if details.Process.Outcome != "EXITED" || details.Process.ExitCode == nil || *details.Process.ExitCode != exitCode {
				t.Fatalf("process=%+v", details.Process)
			}
			if res.Contents[0].Size != int64(len(res.Contents[0].Text)) {
				t.Fatalf("Size=%d want len=%d", res.Contents[0].Size, len(res.Contents[0].Text))
			}
			if !strings.Contains(res.Contents[0].Text, "could not be saved to local storage") {
				t.Fatalf("missing captureFailed preview notice: %q", res.Contents[0].Text)
			}
		}
	})
}

func TestCaptureBudgetDoesNotDetermineOutcome(t *testing.T) {
	call := runtime.CapabilityCall{InvocationID: "101", TimeoutMillis: 100}
	payload := strings.Repeat("x", 100<<10)
	checkPreview := func(t *testing.T, result runtime.CapabilityResult) {
		t.Helper()
		text := result.Contents[0].Text
		_, footer, found := strings.Cut(text, "Capture stopped at the local ")
		if !found || strings.SplitN(footer, "\n", 2)[0] != "65536-byte daemon budget." {
			t.Errorf("unexpected capture footer: %q", text[max(0, len(text)-400):])
		}
	}
	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	expired, stop := context.WithTimeout(t.Context(), 0)
	defer stop()
	for _, tc := range []struct {
		ctx           context.Context
		outcome, note string
	}{{expired, "TIMED_OUT", "Command timed out"}, {cancelled, "CANCELLED", "Operation cancelled"}} {
		t.Run(tc.outcome, func(t *testing.T) {
			capture := newOutputCapture(testProvider(t).Temp, t.TempDir(), call.InvocationID)
			defer capture.Close()
			capture.budget = 64 << 10
			capture.Write([]byte(payload))
			result := exitResult(call, capture, &processRun{ctx: tc.ctx, exit: testProcessExit(0)})
			var d struct {
				Process struct {
					Outcome  string
					ExitCode json.RawMessage
				}
				TextOutput struct{ CaptureTruncated bool }
			}
			if err := json.Unmarshal(result.Details, &d); err != nil || !result.Error || d.Process.Outcome != tc.outcome || d.Process.ExitCode != nil || !d.TextOutput.CaptureTruncated || !strings.Contains(result.Contents[0].Text, tc.note) {
				t.Fatalf("details=%s error=%v err=%v", result.Details, result.Error, err)
			}
			checkPreview(t, result)
		})
	}
	for _, reason := range []string{"", "TIMED_OUT"} {
		t.Run("search-"+reason, func(t *testing.T) {
			writer := newSearchOutputWriter(testProvider(t).Temp, t.TempDir(), call.InvocationID)
			defer writer.Close()
			writer.capture.budget = 64 << 10
			if err := writer.WriteRecord(payload); err != nil {
				t.Fatal(err)
			}
			result := writer.Finish(call, search.SearchOutcome{StopReason: reason, ResultCount: 1}, 10, "No matches", "matches")
			var d struct {
				Search struct {
					Outcome    string
					Incomplete bool
				}
				TextOutput struct{ CaptureTruncated bool }
			}
			if err := json.Unmarshal(result.Details, &d); err != nil || result.Error || !d.TextOutput.CaptureTruncated || d.Search.Outcome != reason || d.Search.Incomplete != (reason != "") || !strings.HasSuffix(result.Contents[0].Text, "daemon budget.") {
				t.Errorf("details=%s error=%v err=%v", result.Details, result.Error, err)
			}
			checkPreview(t, result)
		})
	}
}

func TestG3LimitOutputEnforcesBudgetOnErrorResultsWithoutLosingProcessDetails(t *testing.T) {
	for _, kind := range []string{"text", "binary"} {
		t.Run("tiny-budget-"+kind, func(t *testing.T) {
			const diagnostic = "invalid path"
			call := runtime.CapabilityCall{InvocationID: "101", MaxOutputBytes: int64(len(diagnostic)) - 1}
			input := codedErrorResult(call.InvocationID, "INVALID_ARGUMENT", diagnostic)
			if kind == "binary" {
				input.Contents[0] = runtime.ResultContent{Type: kind, Bytes: []byte(diagnostic), Size: int64(len(diagnostic))}
			}
			got, err := limitOutput(func(context.Context, runtime.CapabilityCall, runtime.CapabilityContext) (runtime.CapabilityResult, error) {
				return input, nil
			})(t.Context(), call, runtime.CapabilityContext{})
			if err != nil || !got.Error || len(got.Contents) != 1 || got.Contents[0].Type != "text" || len(got.Contents[0].Bytes) != 0 || !bytes.Equal(got.Details, input.Details) {
				t.Fatalf("got=%+v err=%v", got, err)
			}
			text := got.Contents[0].Text
			if kind == "text" && text != diagnostic || kind == "binary" && !strings.Contains(text, "exceeds the tool output size limit") {
				t.Fatalf("text=%q", text)
			}
		})
	}
	const budget = 1 << 20
	oversized := strings.Repeat("x", budget+512)

	t.Run("generic-error-cannot-bypass-limitOutput", func(t *testing.T) {
		handler := func(_ context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
			return codedErrorResult(call.InvocationID, "INVALID_ARGUMENT", oversized), nil
		}
		call := runtime.CapabilityCall{InvocationID: "err-big", MaxOutputBytes: budget}
		got, err := limitOutput(handler)(context.Background(), call, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		if !got.Error || int64(len(got.Contents[0].Text)) > budget {
			t.Fatalf("oversized error bypassed limitOutput: err=%v len=%d", got.Error, len(got.Contents[0].Text))
		}
		if !strings.Contains(got.Contents[0].Text, "exceeds the tool output size limit") {
			t.Fatalf("unexpected text=%q", got.Contents[0].Text)
		}
	})

	t.Run("process-error-exceeding-budget-preserves-exit-metadata", func(t *testing.T) {
		handler := func(_ context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
			return runtime.CapabilityResult{
				CallID:   call.InvocationID,
				Error:    true,
				Details:  mustJSON(map[string]any{"code": "FAILED", "process": map[string]any{"outcome": "EXITED", "exitCode": 9}}),
				Contents: []runtime.ResultContent{{Type: "text", Text: oversized, Size: int64(len(oversized))}},
			}, nil
		}
		call := runtime.CapabilityCall{InvocationID: "proc-err-big", MaxOutputBytes: budget}
		got, err := limitOutput(handler)(context.Background(), call, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		if !got.Error || int64(len(got.Contents[0].Text)) > budget {
			t.Fatalf("oversized process error bypassed limitOutput: len=%d", len(got.Contents[0].Text))
		}
		var details struct {
			Process struct {
				Outcome  string `json:"outcome"`
				ExitCode *int   `json:"exitCode"`
			} `json:"process"`
		}
		if err := json.Unmarshal(got.Details, &details); err != nil {
			t.Fatal(err)
		}
		if details.Process.Outcome != "EXITED" || details.Process.ExitCode == nil || *details.Process.ExitCode != 9 {
			t.Fatalf("process metadata lost: details=%s", got.Details)
		}
		if !strings.Contains(got.Contents[0].Text, "[Command exited with code 9.]") {
			t.Fatalf("missing exit code note in %q", got.Contents[0].Text)
		}
	})
}

func TestG3SearchSpillOverMaxOutputSucceeds(t *testing.T) {
	t.Run("grep-spill-over-max-output", func(t *testing.T) {
		p := testProvider(t)
		root := t.TempDir()
		line := strings.Repeat("m", 200) + "\n"
		if err := os.WriteFile(filepath.Join(root, "big.txt"), bytes.Repeat([]byte(line), 6000), 0o600); err != nil {
			t.Fatal(err)
		}
		call := runtime.CapabilityCall{
			InvocationID:   "grep-big",
			Arguments:      mustJSON(map[string]any{"path": root, "pattern": "mmm", "literal": true, "limit": 6000}),
			MaxOutputBytes: 1 << 20,
		}
		got, err := p.Capabilities()["fs.grep"](context.Background(), call, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		if got.Error {
			t.Fatalf("spilled grep over MaxOutputBytes failed: text=%q details=%s", got.Contents[0].Text, got.Details)
		}
		var details struct {
			TextOutput struct {
				Path       string `json:"path"`
				TotalBytes int64  `json:"totalBytes"`
			} `json:"textOutput"`
		}
		if err := json.Unmarshal(got.Details, &details); err != nil {
			t.Fatal(err)
		}
		if details.TextOutput.Path == "" || details.TextOutput.TotalBytes <= 1<<20 {
			t.Fatalf("expected spilled totalBytes > 1 MiB, got %+v", details.TextOutput)
		}
		if got.Contents[0].Size != int64(len(got.Contents[0].Text)) {
			t.Fatalf("ResultContent.Size=%d want preview len=%d", got.Contents[0].Size, len(got.Contents[0].Text))
		}
	})

	t.Run("find-spill-over-max-output", func(t *testing.T) {
		p := testProvider(t)
		root := t.TempDir()
		deepDir := filepath.Join(root, strings.Repeat("d", 120), strings.Repeat("e", 120))
		if err := os.MkdirAll(deepDir, 0o700); err != nil {
			t.Fatal(err)
		}
		for i := 0; i < 4500; i++ {
			name := fmt.Sprintf("file-%05d-%s.txt", i, strings.Repeat("x", 30))
			if err := os.WriteFile(filepath.Join(deepDir, name), nil, 0o600); err != nil {
				t.Fatal(err)
			}
		}
		call := runtime.CapabilityCall{
			InvocationID:   "find-big",
			Arguments:      mustJSON(map[string]any{"path": root, "pattern": "*.txt", "limit": 5000}),
			MaxOutputBytes: 1 << 20,
		}
		got, err := p.Capabilities()["fs.find-files"](context.Background(), call, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		if got.Error {
			t.Fatalf("spilled find over MaxOutputBytes failed: text=%q details=%s", got.Contents[0].Text, got.Details)
		}
		var details struct {
			TextOutput struct {
				Path       string `json:"path"`
				TotalBytes int64  `json:"totalBytes"`
			} `json:"textOutput"`
		}
		if err := json.Unmarshal(got.Details, &details); err != nil {
			t.Fatal(err)
		}
		if details.TextOutput.Path == "" || details.TextOutput.TotalBytes <= 1<<20 {
			t.Fatalf("expected spilled find totalBytes > 1 MiB, got %+v", details.TextOutput)
		}
		if got.Contents[0].Size != int64(len(got.Contents[0].Text)) {
			t.Fatalf("ResultContent.Size=%d want preview len=%d", got.Contents[0].Size, len(got.Contents[0].Text))
		}
	})

	t.Run("search-spill-without-temp-returns-service-failure", func(t *testing.T) {
		root := t.TempDir()
		if err := os.WriteFile(filepath.Join(root, "many.txt"), bytes.Repeat([]byte("hit\n"), inlineOutputLines+50), 0o600); err != nil {
			t.Fatal(err)
		}
		call := runtime.CapabilityCall{
			InvocationID: "no-temp",
			Arguments:    mustJSON(map[string]any{"path": root, "pattern": "hit", "literal": true, "limit": inlineOutputLines + 50}),
		}
		got, err := Provider{}.Capabilities()["fs.grep"](context.Background(), call, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		if !got.Error || !strings.Contains(got.Contents[0].Text, "temporary output storage is unavailable") {
			t.Fatalf("expected service failure without Temp, got %#v", got)
		}
	})
}

func TestP0T2ReadNonImageMediaAndOriginalImageBoundReadWhenFileGrowsAfterStat(t *testing.T) {
	t.Run("non-image-media-grows-after-stat", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "growing.pdf")
		data := append([]byte("%PDF-1.7\n"), bytes.Repeat([]byte("x"), 2<<20)...)
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		call := runtime.CapabilityCall{
			InvocationID:   "grow-media",
			Arguments:      mustJSON(map[string]any{"path": path}),
			MaxOutputBytes: 1 << 20,
		}
		args := arguments{Path: path, Offset: 1, Limit: DefaultReadLimit, ColumnOffset: 1}
		file, err := os.OpenFile(path, os.O_RDONLY|readOpenFlags, 0)
		if err != nil {
			t.Fatal(err)
		}
		got, err := readFile(context.Background(), call, args, file, 100, nil)
		if closeErr := file.Close(); !errors.Is(closeErr, os.ErrClosed) {
			t.Fatalf("budget rejection did not close the file: %v", closeErr)
		}
		if err != nil {
			t.Fatal(err)
		}
		if !got.Error || !strings.Contains(got.Contents[0].Text, "exceeds the tool output size limit") {
			t.Fatalf("readFile did not enforce secondary read limit on grown media file: error=%v len=%d", got.Error, len(got.Contents[0].Bytes))
		}
	})

	t.Run("original-image-grows-after-stat", func(t *testing.T) {
		var encoded bytes.Buffer
		if err := png.Encode(&encoded, image.NewNRGBA(image.Rect(0, 0, 2, 2))); err != nil {
			t.Fatal(err)
		}
		data := append(encoded.Bytes(), bytes.Repeat([]byte("p"), 2<<20)...)
		path := filepath.Join(t.TempDir(), "growing.png")
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		call := runtime.CapabilityCall{
			InvocationID:   "grow-img",
			Arguments:      mustJSON(map[string]any{"path": path}),
			MaxOutputBytes: 1 << 20,
			ImageInputTier: runtime.ImageInputTierOriginal,
		}
		args := arguments{Path: path, Offset: 1, Limit: DefaultReadLimit, ColumnOffset: 1}
		file, err := os.OpenFile(path, os.O_RDONLY|readOpenFlags, 0)
		if err != nil {
			t.Fatal(err)
		}
		got, err := readFile(context.Background(), call, args, file, 100, nil)
		if closeErr := file.Close(); !errors.Is(closeErr, os.ErrClosed) {
			t.Fatalf("budget rejection did not close the file: %v", closeErr)
		}
		if err != nil {
			t.Fatal(err)
		}
		if !got.Error || !strings.Contains(got.Contents[0].Text, "exceeds the tool output size limit") {
			t.Fatalf("readFile did not enforce secondary read limit on grown ORIGINAL image: error=%v", got.Error)
		}
	})
}

func TestP0T2ReadDirectoryBoundsEntriesAndMemoryWithDeterministicPagination(t *testing.T) {
	dir := t.TempDir()
	for i := 0; i < 600; i++ {
		if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("item-%04d.txt", i)), nil, 0o600); err != nil {
			t.Fatal(err)
		}
	}

	// Deterministic lexicographic pagination across pages.
	page1 := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": dir, "offset": 1, "limit": 3}, nil)
	if page1.Error || !strings.Contains(page1.Contents[0].Text, "item-0000.txt\nitem-0001.txt\nitem-0002.txt\n\n[Showing entries 1-3 of 600. Next: offset=4.]") {
		t.Fatalf("page1=%#v", page1)
	}
	page2 := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": dir, "offset": 4, "limit": 2}, nil)
	if page2.Error || !strings.Contains(page2.Contents[0].Text, "item-0003.txt\nitem-0004.txt\n\n[Showing entries 4-5 of 600. Next: offset=6.]") {
		t.Fatalf("page2=%#v", page2)
	}

	// Entry-count cap rejects cleanly.
	oldMaxEntries := maxReadDirectoryEntries
	oldMaxBytes := maxReadDirectoryNameBytes
	t.Cleanup(func() {
		maxReadDirectoryEntries = oldMaxEntries
		maxReadDirectoryNameBytes = oldMaxBytes
	})
	maxReadDirectoryEntries = 100
	overEntries := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": dir, "offset": 1, "limit": 10}, nil)
	if !overEntries.Error || !strings.Contains(overEntries.Contents[0].Text, "listing limit") {
		t.Fatalf("expected entry limit rejection, got %#v", overEntries)
	}

	// Name-bytes memory cap rejects cleanly.
	maxReadDirectoryEntries = oldMaxEntries
	maxReadDirectoryNameBytes = 200
	overBytes := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": dir, "offset": 1, "limit": 50}, nil)
	if !overBytes.Error || !strings.Contains(overBytes.Contents[0].Text, "memory limit") {
		t.Fatalf("expected memory limit rejection, got %#v", overBytes)
	}
}

func TestP0T2WriteAndEditRejectOversizeOriginalFile(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "huge.txt")
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := f.Truncate((64 << 20) + 1); err != nil {
		f.Close()
		t.Fatal(err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}

	if _, err := PreviewWrite(path, "small\n"); err == nil || !strings.Contains(strings.ToLower(err.Error()), "limit") {
		t.Fatalf("PreviewWrite on >64 MiB file err=%v, want size limit rejection", err)
	}
	if _, err := Write(path, "small\n", nil); err == nil || !strings.Contains(strings.ToLower(err.Error()), "limit") {
		t.Fatalf("Write on >64 MiB file err=%v, want size limit rejection", err)
	}
	editRes := invokeCoding(t, Provider{}, "fs.edit.preview", editArgs(path, replace("a", "b")), nil)
	if !editRes.Error || !strings.Contains(strings.ToLower(editRes.Contents[0].Text), "limit") {
		t.Fatalf("fs.edit.preview on >64 MiB file=%#v, want size limit rejection", editRes)
	}
	info, err := os.Stat(path)
	if err != nil || info.Size() != (64<<20)+1 {
		t.Fatalf("file was modified: info=%v err=%v", info, err)
	}
}

func TestP0T2NumberedDiffRejectsOversizeDiffWithoutFullAmplification(t *testing.T) {
	t.Run("distinct-bytes-early-rejection", func(t *testing.T) {
		oldText := strings.Repeat("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", 120_000)
		newText := strings.Repeat("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n", 120_000)

		goruntime.GC()
		var diffBefore, diffAfter goruntime.MemStats
		goruntime.ReadMemStats(&diffBefore)
		if _, err := numberedDiffWithBudget(oldText, newText, maxReviewBytes); err != errDiffBudgetExceeded {
			t.Fatalf("numberedDiffWithBudget err=%v, want errDiffBudgetExceeded", err)
		}
		goruntime.ReadMemStats(&diffAfter)
		if diffAlloc := diffAfter.TotalAlloc - diffBefore.TotalAlloc; diffAlloc > 64<<10 {
			t.Fatalf("numberedDiffWithBudget allocated %d bytes on oversized diff (expected < 64 KiB)", diffAlloc)
		}

		path := filepath.Join(t.TempDir(), "diff.txt")
		if err := os.WriteFile(path, []byte(oldText), 0o600); err != nil {
			t.Fatal(err)
		}
		goruntime.GC()
		var before, after goruntime.MemStats
		goruntime.ReadMemStats(&before)
		_, err := PreviewWrite(path, newText)
		goruntime.ReadMemStats(&after)
		if err == nil || !strings.Contains(err.Error(), "review transport limit") {
			t.Fatalf("PreviewWrite err=%v, want review transport limit", err)
		}
		allocBytes := after.TotalAlloc - before.TotalAlloc
		if allocBytes > 20<<20 {
			t.Fatalf("PreviewWrite diff budget check allocated %d bytes (expected bounded < 20 MiB)", allocBytes)
		}
	})

	t.Run("same-byte-histogram-bounded-during-diff-render", func(t *testing.T) {
		// Reordered identical byte multiset bypasses histogram L1 and exercises edit/render bounds.
		var oldBuf, newBuf strings.Builder
		for i := 0; i < 40_000; i++ {
			fmt.Fprintf(&oldBuf, "line-%06d-payload\n", i)
		}
		for i := 39_999; i >= 0; i-- {
			fmt.Fprintf(&newBuf, "line-%06d-payload\n", i)
		}
		_, err := numberedDiffWithBudget(oldBuf.String(), newBuf.String(), maxReviewBytes)
		if err != errDiffBudgetExceeded {
			t.Fatalf("numberedDiffWithBudget err=%v, want errDiffBudgetExceeded", err)
		}
	})
}
