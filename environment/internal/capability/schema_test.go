package capability

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// TestSchemas_DeclareEveryCapability verifies the embedded contract set and the 1.0.0 schema changes.
func TestSchemas_DeclareEveryCapability(t *testing.T) {
	schemas, err := Schemas()
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		"agent.context",
		"fs.edit", "fs.edit.preview", "fs.find-files", "fs.grep", "fs.read", "fs.write", "fs.write.preview", "host.directories",
		"lsp.goto-definition", "lsp.java-decompile", "lsp.workspace-symbols", "process.exec",
	}
	if len(schemas) != len(want) {
		t.Fatalf("got %d schemas, want %d", len(schemas), len(want))
	}
	executors := make(map[string]runtime.CapabilityExecutor, len(want))
	for _, id := range want {
		if _, ok := schemas[id]; !ok {
			t.Errorf("missing schema %q", id)
		}
		executors[id] = func(context.Context, runtime.CapabilityCall, runtime.CapabilityContext) (runtime.CapabilityResult, error) {
			return runtime.CapabilityResult{}, nil
		}
	}
	declarations, err := Declare(executors)
	if err != nil {
		t.Fatal(err)
	}
	if len(declarations) != len(want) || declarations[0].ID != "agent.context" {
		t.Fatalf("declaration set=%v", declarations)
	}
	if _, err := Declare(map[string]runtime.CapabilityExecutor{"missing": func(context.Context, runtime.CapabilityCall, runtime.CapabilityContext) (runtime.CapabilityResult, error) {
		return runtime.CapabilityResult{}, nil
	}}); err == nil {
		t.Fatal("undeclared executor was accepted")
	}

	var grep struct {
		Properties map[string]json.RawMessage `json:"properties"`
	}
	if err := json.Unmarshal(schemas["fs.grep"], &grep); err != nil {
		t.Fatal(err)
	}
	if _, ok := grep.Properties["include"]; !ok {
		t.Fatal("fs.grep schema does not declare include")
	}

	for _, id := range []string{"fs.grep", "fs.find-files"} {
		var schema struct {
			Properties map[string]json.RawMessage `json:"properties"`
		}
		if err := json.Unmarshal(schemas[id], &schema); err != nil {
			t.Fatal(err)
		}
		if _, exists := schema.Properties["glob"]; exists {
			t.Fatalf("%s still declares glob", id)
		}
	}

	var position struct {
		Description string `json:"description"`
	}
	var definition struct {
		Properties map[string]json.RawMessage `json:"properties"`
	}
	if err := json.Unmarshal(schemas["lsp.goto-definition"], &definition); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(definition.Properties["character"], &position); err != nil {
		t.Fatal(err)
	}
	if position.Description != "1-based Unicode code-point column at the target position. Defaults to 1." {
		t.Fatalf("character description=%q", position.Description)
	}
}
