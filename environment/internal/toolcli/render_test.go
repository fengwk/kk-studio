package toolcli

import (
	"encoding/base64"
	"encoding/json"
	"reflect"
	"strings"
	"testing"
)

func TestRenderListUsesDeterministicTypeScriptSignatures(t *testing.T) {
	result := json.RawMessage(`{"tools":[{"name":"z.last","description":"Last","inputSchema":{"type":"object","properties":{}}},{"name":"search","description":"Search tools","inputSchema":{"type":"object","required":["query"],"properties":{"query":{"type":"string","description":"Search phrase"},"tags":{"type":"array","items":{"type":"string"}},"meta":{"type":"object","properties":{"rank":{"type":"integer"}}},"limit":{"type":"integer"},"mode":{"enum":["fast","safe"]},"filter":{"anyOf":[{"type":"string"},{"type":"null"}]}}}}]}`)
	compact, err := RenderList(result, false)
	if err != nil {
		t.Fatal(err)
	}
	wantOrder := "search(query: string, options?: Record<string, unknown>): Promise<unknown>\n  Search tools\n  - query: string — Search phrase\n  Optional parameters folded (use --all-parameters): filter, limit, meta, mode, tags\n\nz.last(): Promise<unknown>\n  Last"
	if compact != wantOrder {
		t.Fatalf("compact listing:\n%s\nwant:\n%s", compact, wantOrder)
	}
	full, err := RenderList(result, true)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{`filter?: string | null`, `limit?: number`, `meta?: { rank?: number }`, `mode?: "fast" | "safe"`, `tags?: string[]`, `- tags (optional): string[]`} {
		if !strings.Contains(full, want) {
			t.Errorf("full listing missing %q:\n%s", want, full)
		}
	}
	for _, invalid := range []json.RawMessage{[]byte(`{}`), []byte(`{"tools":[{"target":"host"}]}`)} {
		if _, err := RenderList(invalid, false); err == nil {
			t.Errorf("RenderList(%s) should fail", invalid)
		}
	}
}

func TestRenderCallEmitsPlainTextAndReportsFailures(t *testing.T) {
	got, err := RenderCall(json.RawMessage(`{"contents":[{"type":"text","text":"hello"},{"type":"text","text":"/tmp/result.txt"}],"error":false}`))
	if err != nil || got != "hello\n/tmp/result.txt" {
		t.Fatalf("RenderCall() = %q, %v", got, err)
	}
	for _, tc := range []struct {
		input string
		issue string
	}{
		{`{"contents":[{"type":"text","text":"secret provider response"}],"error":true}`, "secret provider response"},
		{`{"issue":"secret provider response"}`, "secret provider response"},
		{`{"contents":[],"error":true}`, "tool execution failed"},
		{`{"contents":[{"type":"text","text":"first"},{"type":"text","text":"second"}],"error":true}`, "first\nsecond"},
	} {
		if _, err := RenderCall(json.RawMessage(tc.input)); err == nil || err.Error() != tc.issue {
			t.Errorf("RenderCall(%s) error = %v, want %q", tc.input, err, tc.issue)
		}
	}
	if _, err := RenderCall([]byte(`{"contents":[]}`)); err == nil {
		t.Fatal("call result without error status should fail")
	}
}

func TestMaterializeWritesBinaryAndLongTextAsPathsOnly(t *testing.T) {
	binary := []byte{0, 1, 2, 255}
	encoded := base64.StdEncoding.EncodeToString(binary)
	longText := strings.Repeat("λ", LongTextLimit/2+1)
	input, err := json.Marshal(map[string]any{
		"contents": []any{
			map[string]string{"type": "text", "text": "short"},
			map[string]string{"type": "text", "text": longText},
			map[string]string{"type": "binary", "data": encoded, "mimeType": "image/png"},
		},
		"error": false,
		"extra": "kept",
	})
	if err != nil {
		t.Fatal(err)
	}
	var writes [][]byte
	var suffixes []string
	result, err := Materialize(input, func(content []byte, suffix string) (string, error) {
		writes = append(writes, append([]byte(nil), content...))
		suffixes = append(suffixes, suffix)
		return "/temp/output" + suffix, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(writes, [][]byte{[]byte(longText), binary}) || !reflect.DeepEqual(suffixes, []string{".txt", ".png"}) {
		t.Fatalf("writer calls bytes=%d suffixes=%v", len(writes), suffixes)
	}
	var envelope map[string]any
	if err := json.Unmarshal(result, &envelope); err != nil {
		t.Fatal(err)
	}
	contents := envelope["contents"].([]any)
	first := contents[0].(map[string]any)
	second := contents[1].(map[string]any)
	third := contents[2].(map[string]any)
	if first["text"] != "short" || second["text"] != "/temp/output.txt" || third["text"] != "/temp/output.png" || envelope["error"] != false || envelope["extra"] != "kept" {
		t.Fatalf("materialized output is not path-only: %s", result)
	}
}

func TestMaterializeWritesBinaryAndLongTextForFailedResults(t *testing.T) {
	binary := []byte{0, 1, 2, 255}
	encoded := base64.StdEncoding.EncodeToString(binary)
	longText := strings.Repeat("λ", LongTextLimit/2+1)
	input, err := json.Marshal(map[string]any{
		"contents": []any{
			map[string]string{"type": "text", "text": longText},
			map[string]string{"type": "binary", "data": encoded, "mimeType": "image/png"},
		},
		"error": true,
	})
	if err != nil {
		t.Fatal(err)
	}
	var suffixes []string
	result, err := Materialize(input, func(content []byte, suffix string) (string, error) {
		suffixes = append(suffixes, suffix)
		return "/temp/output" + suffix, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(suffixes, []string{".txt", ".png"}) {
		t.Fatalf("writer suffixes=%v", suffixes)
	}
	var envelope map[string]any
	if err := json.Unmarshal(result, &envelope); err != nil {
		t.Fatal(err)
	}
	contents, ok := envelope["contents"].([]any)
	if !ok || len(contents) != 2 || envelope["error"] != true {
		t.Fatalf("failed result was not materialized: %s", result)
	}
	first, _ := contents[0].(map[string]any)
	second, _ := contents[1].(map[string]any)
	if first["text"] != "/temp/output.txt" || second["text"] != "/temp/output.png" {
		t.Fatalf("failed result contents are not path-only: %s", result)
	}
}

func TestMaterializeValidatesBeforeWriting(t *testing.T) {
	input := json.RawMessage(`{"contents":[{"type":"binary","data":"AA==","mimeType":"image/png"},{"type":"binary","data":"%%%","mimeType":"image/png"}],"error":false}`)
	writes := 0
	result, err := Materialize(input, func([]byte, string) (string, error) { writes++; return "path", nil })
	if err == nil || result != nil || writes != 0 {
		t.Fatalf("result=%s err=%v writes=%d", result, err, writes)
	}
}

func TestMaterializeRejectsNullBeforeWrites(t *testing.T) {
	for _, input := range []string{`{"contents":[{"type":"binary","data":"AA==","mimeType":"image/png"}],"error":null}`, `{"contents":null,"error":false}`} {
		writes := 0
		out, err := Materialize(json.RawMessage(input), func([]byte, string) (string, error) { writes++; return "path", nil })
		if err == nil || out != nil || writes != 0 {
			t.Errorf("%s: result=%s err=%v writes=%d", input, out, err, writes)
		}
	}
}

func TestMaterializePreservesIssueAndRejectsInvalidContent(t *testing.T) {
	issue := json.RawMessage(`{"issue":"Plugin tool not found"}`)
	preserved, err := Materialize(issue, nil)
	if err != nil || string(preserved) != string(issue) {
		t.Fatalf("issue was not preserved: %s, %v", preserved, err)
	}
	if _, err := Materialize(json.RawMessage(`{"issue":""}`), nil); err == nil {
		t.Fatal("empty issue should fail")
	}
	invalid := json.RawMessage(`{"contents":[{"type":"binary","data":"%%%","mimeType":"image/png"}],"error":false}`)
	if _, err := Materialize(invalid, func([]byte, string) (string, error) { return "path", nil }); err == nil {
		t.Fatal("invalid base64 should fail")
	}
	valid := json.RawMessage(`{"contents":[{"type":"binary","data":"AA==","mimeType":"application/octet-stream"}],"error":false}`)
	if _, err := Materialize(valid, func([]byte, string) (string, error) { return "", nil }); err == nil {
		t.Fatal("empty path should fail")
	}
}
