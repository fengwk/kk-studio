package toolcli

import (
	"bytes"
	"encoding/json"
	"path/filepath"
	"reflect"
	"testing"
)

func TestNormalizeArguments(t *testing.T) {
	got, err := NormalizeArguments([]string{"--query", "hello world", "--file", "@input", "count=2"}, nil,
		func(path string) ([]byte, error) {
			if path != "input" {
				t.Fatalf("unexpected path %q", path)
			}
			return []byte("local text"), nil
		})
	if err != nil {
		t.Fatal(err)
	}
	want := []string{"query=hello world", "file=local text", "count=2"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("NormalizeArguments() = %#v, want %#v", got, want)
	}
}

func TestNormalizePluginArgumentsPreservesFileReference(t *testing.T) {
	got, files, err := NormalizePluginArguments([]string{"--file", "@upload.bin", "text=@literal"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(got, []string{"file=@upload.bin", "text=@literal"}) {
		t.Fatalf("canonical arguments = %#v", got)
	}
	if !filepath.IsAbs(files["file"]) || filepath.Base(files["file"]) != "upload.bin" || len(files) != 1 {
		t.Fatalf("file references = %#v", files)
	}
	if _, _, err := NormalizePluginArguments([]string{"--args", `{}`, "--file", "@upload.bin"}, nil); err == nil {
		t.Fatal("JSON arguments and file references should not be combined")
	}
}

func TestNormalizePluginJSONArgumentsFromStdin(t *testing.T) {
	args, files, err := NormalizePluginArguments([]string{"--args", "-"}, bytes.NewBufferString(`{"input":"@literal"}`))
	if err != nil || len(files) != 0 || !reflect.DeepEqual(args, []string{"--args", `{"input":"@literal"}`}) {
		t.Fatalf("plugin stdin = %q, files %v, err %v", args, files, err)
	}
}

func TestNormalizeJSONArguments(t *testing.T) {
	var stdin bytes.Buffer
	stdin.WriteString(`{"value":4}`)
	got, err := NormalizeArguments([]string{"--args", "-"}, &stdin, nil)
	if err != nil || !reflect.DeepEqual(got, []string{"--args", `{"value":4}`}) {
		t.Fatalf("stdin JSON args = %#v, %v", got, err)
	}
	if _, err := NormalizeArguments([]string{"x=1", "--args", `{}`}, nil, nil); err == nil {
		t.Fatal("mixed JSON and key/value arguments should fail")
	}
}

func TestArgumentsUsesSchemaAndPreservesJSONTypes(t *testing.T) {
	schema := json.RawMessage(`{"type":"object","properties":{"text":{"type":"string","enum":["1","2"]},"unionText":{"type":["string","null"]},"enumText":{"enum":["true","false"]},"count":{"type":"integer"},"active":{"type":"boolean"},"nothing":{"type":"null"}}}`)
	got, err := Arguments([]string{"text=1", "unionText=null", "enumText=true", "count=12", "active=false", "nothing=null"}, schema, nil)
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"text": "1", "unionText": "null", "enumText": "true", "count": int64(12), "active": false, "nothing": nil}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("Arguments() = %#v, want %#v", got, want)
	}
	got, err = Arguments([]string{"--args", `{"text":9007199254740993,"count":"12","active":true}`}, schema, nil)
	if err != nil || got["text"] != json.Number("9007199254740993") || got["count"] != "12" || got["active"] != true {
		t.Fatalf("explicit JSON types were changed: %#v, %v", got, err)
	}
}

func TestArgumentsRejectsDuplicateAndInvalidVectors(t *testing.T) {
	for _, args := range [][]string{{"x=1", "x=2"}, {"missing-separator"}, {"--args", `[]`}} {
		if _, err := Arguments(args, nil, nil); err == nil {
			t.Errorf("Arguments(%q) should fail", args)
		}
	}
}

func TestTargetTool(t *testing.T) {
	for _, test := range []struct {
		value  string
		target string
		tool   string
	}{
		{value: "server.search", target: "server", tool: "search"},
		{value: "section.server.search", target: "section.server", tool: "search"},
	} {
		target, tool, err := TargetTool(test.value)
		if err != nil || target != test.target || tool != test.tool {
			t.Errorf("TargetTool(%q) = %q, %q, %v, want %q, %q", test.value, target, tool, err, test.target, test.tool)
		}
	}
	for _, value := range []string{"", ".search", "server."} {
		if _, _, err := TargetTool(value); err == nil {
			t.Errorf("TargetTool(%q) should fail", value)
		}
	}
}

func TestArgumentsStringNumbersRemainStringsWithoutSchema(t *testing.T) {
	got, err := Arguments([]string{"text=012"}, nil, nil)
	if err != nil || got["text"] != "012" {
		t.Fatalf("unschematized value should remain textual: %#v, %v", got, err)
	}
}
