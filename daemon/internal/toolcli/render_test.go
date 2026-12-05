package toolcli

import (
	"encoding/base64"
	"encoding/json"
	"reflect"
	"strings"
	"testing"
)

func TestRenderListUsesDeterministicTypeScriptSignatures(t *testing.T) {
	result := json.RawMessage(`{"tools":[{"target":"z","name":"last","description":"Last","inputSchema":{"type":"object","properties":{}}},{"target":"host","name":"search","description":"Search tools","inputSchema":{"type":"object","required":["query"],"properties":{"query":{"type":"string","description":"Search phrase"},"tags":{"type":"array","items":{"type":"string"}},"meta":{"type":"object","properties":{"rank":{"type":"integer"}}},"limit":{"type":"integer"},"mode":{"enum":["fast","safe"]},"filter":{"anyOf":[{"type":"string"},{"type":"null"}]}}}}]}`)
	compact, err := RenderList(result, false)
	if err != nil {
		t.Fatal(err)
	}
	wantOrder := "host.search(query: string, options?: Record<string, unknown>): Promise<unknown>\n  Search tools\n  - query: string — Search phrase\n  Optional parameters folded (use --all-parameters): filter, limit, meta, mode, tags\n\nz.last(): Promise<unknown>\n  Last"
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

func TestRenderCallEmitsPlainTextAndSanitizesFailures(t *testing.T) {
	got, err := RenderCall(json.RawMessage(`{"contents":[{"type":"text","text":"hello"},{"type":"text","text":"/tmp/result.txt"}],"error":false}`))
	if err != nil || got != "hello\n/tmp/result.txt" {
		t.Fatalf("RenderCall() = %q, %v", got, err)
	}
	for _, failed := range []json.RawMessage{
		[]byte(`{"contents":[{"type":"text","text":"secret provider response"}],"error":true}`),
		[]byte(`{"issue":"secret provider response"}`),
	} {
		if _, err := RenderCall(failed); err != ErrToolFailed {
			t.Errorf("RenderCall(%s) error = %v, want sanitized failure", failed, err)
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

func TestMaterializeSanitizesFailuresAndRejectsInvalidContent(t *testing.T) {
	failed := json.RawMessage(`{"contents":[{"type":"text","text":"secret"}],"error":true}`)
	sanitized, err := Materialize(failed, nil)
	if err != nil || string(sanitized) != `{"issue":"tool execution failed"}` {
		t.Fatalf("failure was not sanitized: %s, %v", sanitized, err)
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
