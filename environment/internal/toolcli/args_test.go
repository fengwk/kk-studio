package toolcli

import (
	"bytes"
	"encoding/json"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func TestNormalizeArguments(t *testing.T) {
	got, err := NormalizeArguments([]string{"--query", "hello world", "--file", "@input", "--count=2"}, nil,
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
	if _, err := NormalizeArguments([]string{"--x=1", "--args", `{}`}, nil, nil); err == nil {
		t.Fatal("mixed JSON and named arguments should fail")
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

func TestNormalizeArgumentsRejectsInvalidFlags(t *testing.T) {
	for _, args := range [][]string{
		{"x=1"}, {"--=1"}, {"---x=1"}, {"--bad name=1"}, {"--tool=x"}, {"--args={}"},
		{"--x"}, {"--x", "--y=1"}, {"--x=1", "--x", "2"}, {"--x=@"}, {"--x=\xff"},
	} {
		if _, err := NormalizeArguments(args, nil, nil); err == nil {
			t.Errorf("NormalizeArguments(%q) should fail", args)
		}
	}
}

func TestArgumentsNullableScalars(t *testing.T) {
	schema := json.RawMessage(`{"properties":{
		"count":{"anyOf":[{"type":"null"},{"type":"integer"}]},
		"active":{"oneOf":[{"type":"boolean"},{"type":"null"}]},
		"ratio":{"type":["number","null"]},
		"label":{"anyOf":[{"type":"string"},{"type":"null"}]},
		"numeric":{"anyOf":[{"type":"integer"},{"type":["number","null"]}]}
	}}`)
	for _, test := range []struct {
		flags []string
		want  map[string]any
	}{
		{[]string{"--count", "42", "--active=false", "--ratio=-1.25e2", "--label=001", "--numeric=2.5"},
			map[string]any{"count": int64(42), "active": false, "ratio": json.Number("-1.25e2"), "label": "001", "numeric": json.Number("2.5")}},
		{[]string{"--count=null", "--active=null", "--ratio=null", "--label=null"},
			map[string]any{"count": nil, "active": nil, "ratio": nil, "label": "null"}},
		{[]string{"--count=12.30e1"}, map[string]any{"count": json.Number("12.30e1")}},
		{[]string{"--count=9223372036854775808"}, map[string]any{"count": json.Number("9223372036854775808")}},
	} {
		canonical, err := NormalizeArguments(test.flags, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		got, err := Arguments(canonical, schema, nil)
		if err != nil || !reflect.DeepEqual(got, test.want) {
			t.Errorf("Arguments(%q) = %#v, %v; want %#v", canonical, got, err, test.want)
		}
	}
}

func TestArgumentsRejectsInvalidOrAmbiguousScalars(t *testing.T) {
	for _, test := range []struct {
		property string
		value    string
	}{
		{`{"type":"integer"}`, `null`},
		{`{"anyOf":[{"type":"integer"},{"type":"null"}]}`, `012`},
		{`{"type":["integer","null"]}`, `1.01e1`},
		{`{"type":"number"}`, `1 true`},
		{`{"oneOf":[{"type":"boolean"},{"type":"null"}]}`, `"false"`},
		{`{"type":"boolean"}`, `TRUE`},
		{`{"type":["boolean","integer"]}`, `true`},
		{`{"anyOf":[{"type":"string"},{"type":"integer"}]}`, `001`},
		{`{"oneOf":[{"type":"integer"},{"type":"number"}]}`, `1`},
		{`{"anyOf":[{"type":"integer"},{}]}`, `1`},
		{`{"type":"array"}`, `[1]`},
	} {
		schema := json.RawMessage(`{"properties":{"value":` + test.property + `}}`)
		if got, err := Arguments([]string{"value=" + test.value}, schema, nil); err == nil || !strings.Contains(err.Error(), "--args") || got != nil {
			t.Errorf("Arguments with %s and %q = %#v, %v; want a --args diagnostic", test.property, test.value, got, err)
		}
	}
}

func TestArgumentsExplicitJSONRejectsDuplicateKeys(t *testing.T) {
	for _, value := range []string{`{"n":1,"n":2}`, `{"items":[{"key":null,"k\u0065y":false}]}`} {
		args := []string{"--args", value}
		if _, err := NormalizeArguments(args, nil, nil); err == nil || !strings.Contains(err.Error(), "duplicate") {
			t.Errorf("NormalizeArguments(%q) = %v; want duplicate error", args, err)
		}
		if _, err := Arguments(args, nil, nil); err == nil || !strings.Contains(err.Error(), "duplicate") {
			t.Errorf("Arguments(%q) = %v; want duplicate error", args, err)
		}
	}
	got, err := Arguments([]string{"--args", "-"}, nil, strings.NewReader(`{"tool":"@literal","value":[{"args":null},{"args":"001"}]}`))
	want := map[string]any{"tool": "@literal", "value": []any{map[string]any{"args": nil}, map[string]any{"args": "001"}}}
	if err != nil || !reflect.DeepEqual(got, want) {
		t.Fatalf("explicit JSON from stdin = %#v, %v; want %#v", got, err, want)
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
