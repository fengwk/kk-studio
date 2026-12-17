package coding

import (
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// Capability roots and search arguments are preflighted.
func TestSearchCapabilityRejectsInvalidRootsAndNUL(t *testing.T) {
	for _, test := range []struct{ capability, field string }{
		{"fs.find-files", "glob"},
		{"fs.grep", "pattern"},
	} {
		result := invokeCoding(t, Provider{}, test.capability, map[string]any{
			"path": "relative", test.field: "x",
		}, nil)
		if !result.Error || !strings.Contains(result.Contents[0].Text, "absolute path") {
			t.Errorf("%s relative root result=%#v", test.capability, result)
		}
	}

	file := filepath.Join(t.TempDir(), "file.txt")
	if err := os.WriteFile(file, []byte("x\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	result := invokeCoding(t, Provider{}, "fs.find-files", map[string]any{
		"path": file, "glob": "*",
	}, nil)
	if !result.Error || !strings.Contains(result.Contents[0].Text, "path must be a directory") {
		t.Fatalf("find file root result=%#v", result)
	}

	root := t.TempDir()
	for _, test := range []struct {
		name, capability string
		args             map[string]any
		want             string
	}{
		{"find glob", "fs.find-files", map[string]any{"path": root, "glob": "\x00"}, "glob must not contain NUL"},
		{"grep pattern", "fs.grep", map[string]any{"path": root, "pattern": "\x00"}, "pattern must not contain NUL"},
		{"grep glob", "fs.grep", map[string]any{"path": root, "pattern": "x", "glob": "\x00"}, "glob must not contain NUL"},
	} {
		t.Run(test.name, func(t *testing.T) {
			result := invokeCoding(t, Provider{}, test.capability, test.args, nil)
			if !result.Error || !strings.Contains(result.Contents[0].Text, test.want) {
				t.Fatalf("result=%#v want %q", result, test.want)
			}
		})
	}
}

// Grep cancellation remains a CANCELLED error with incomplete search details.
func TestGrepCancellationReturnsCancelledError(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "a.txt"), []byte("x\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	arguments, err := json.Marshal(map[string]any{"path": root, "pattern": "z"})
	if err != nil {
		t.Fatal(err)
	}
	result, err := Provider{}.grepCapability(ctx, runtime.CapabilityCall{InvocationID: "cancelled-grep", Arguments: arguments}, runtime.CapabilityContext{})
	if err != nil || !result.Error || len(result.Contents) != 1 || result.Contents[0].Text != "[Search cancelled; results are incomplete.]" {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	var details struct {
		Code   string `json:"code"`
		Search struct {
			Outcome    string `json:"outcome"`
			Incomplete bool   `json:"incomplete"`
		} `json:"search"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	if details.Code != "CANCELLED" || details.Search.Outcome != "CANCELLED" || !details.Search.Incomplete {
		t.Fatalf("details=%s", result.Details)
	}
}

// Git's local exclude applies to grep, while .ignore does not.
func TestGrepIgnoreSources(t *testing.T) {
	root := t.TempDir()
	if output, err := exec.Command("git", "init", "-q", root).CombinedOutput(); err != nil {
		t.Fatalf("git init: %s %v", output, err)
	}
	for path, content := range map[string]string{
		filepath.Join(root, ".git", "info", "exclude"): "excluded.txt\n",
		filepath.Join(root, ".ignore"):                 "ignored.txt\n",
		filepath.Join(root, "excluded.txt"):            "needle\n",
		filepath.Join(root, "ignored.txt"):             "needle\n",
	} {
		if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	result := invokeCoding(t, Provider{}, "fs.grep", map[string]any{"path": root, "pattern": "needle"}, nil)
	if result.Error || len(result.Contents) != 1 || result.Contents[0].Text != "ignored.txt:1:needle" {
		t.Fatalf("result=%#v", result)
	}
}
