package lsp

import (
	"context"
	"encoding/json"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func TestDocument_DefinitionLiteralPercent(t *testing.T) {
	client := &Client{positionEncoding: "utf-16"}
	for _, name := range []string{"100%.go", "a%20b.go"} {
		path := filepath.Join(t.TempDir(), name)
		writeFixture(t, path, []byte("😀x\n"))
		got := locationTextWithColumn(pathURI(path), &Range{Start: &Position{Character: 2}}, client.definitionColumn)
		if want := path + ":1:2"; got != want {
			t.Errorf("location = %q, want %q", got, want)
		}
	}
}

// Exercise malformed and incomplete definition/symbol results.
func TestDocument_FormattingEdges(t *testing.T) {
	client := &Client{positionEncoding: "utf-16"}
	locations := client.formatDefinitionLocations(mustDefinitionResult(t, `[{"targetUri":"jdt://contents/module/Type.class","targetRange":{"start":{"line":2,"character":4}}},null,{"uri":"custom://host/path"},{"uri":""}]`))
	wantLocations := []string{"jdt://contents/module/Type.class:3:5", "custom://host/path", "unknown"}
	if !reflect.DeepEqual(locations, wantLocations) {
		t.Fatalf("locations = %v, want %v", locations, wantLocations)
	}
	var malformed DefinitionResult
	if err := json.Unmarshal([]byte(`[`), &malformed); err == nil {
		t.Fatal("malformed location list unexpectedly succeeded")
	}

	symbols := formatSymbols(mustWorkspaceSymbolsResult(t, `[{"kind":99,"location":{"uri":"file:///tmp/Type.java"}},null,{"name":"Named","kind":1}]`), 10)
	wantSymbols := []string{"unknown (unknown) - file:///tmp/Type.java", "Named (File) - unknown"}
	if !reflect.DeepEqual(symbols, wantSymbols) {
		t.Fatalf("symbols = %v, want %v", symbols, wantSymbols)
	}
	var invalidSymbols WorkspaceSymbolsResult
	if err := json.Unmarshal([]byte(`{}`), &invalidSymbols); err == nil {
		t.Fatal("non-array symbols unexpectedly succeeded")
	}
}

// Rejects JDT targets on other servers and maps an empty decompile response.
func TestDocument_JavaDecompileFailures(t *testing.T) {
	target, err := parseClassTarget("jdt://contents/java.base/java/lang/String.class")
	if err != nil {
		t.Fatal(err)
	}
	plain := &Client{server: ServerConfig{ID: "plain"}}
	if _, err := plain.JavaDecompile(context.Background(), target); err == nil || err.Error() != "Decompiling a jdt:// target requires jdtls" {
		t.Fatalf("non-JDT decompile error = %v", err)
	}

	supervisor := &fakeSupervisor{emptyMethod: "java/classFileContents"}
	client, err := Launch(context.Background(), ServerConfig{ID: "jdtls", Command: []string{"jdtls"}}, t.TempDir(), "jdtls", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	if _, err = client.JavaDecompile(context.Background(), target); err == nil || err.Error() != "Could not load or decompile the class target" {
		t.Fatalf("empty decompile error = %v", err)
	}
	if err = client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}
