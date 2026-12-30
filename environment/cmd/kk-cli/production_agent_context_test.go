package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

// The production agent.context capability reads the bound card root rather than
// the daemon user's global ~/.agents/skills directory.
func TestProductionAgentContextUsesCardRoot(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	underTest := newProductionRuntimeUnderTest(t)
	cwd := t.TempDir()
	writeProductionSkill(t, filepath.Join(home, ".agents", "skills", "host"), "host", "Host")
	const card, shared = "9007199254740993", "9007199254740994"
	for id, name := range map[string]string{card: "card", shared: "shared"} {
		directory := filepath.Join(underTest.dataDir, "skills", id)
		writeProductionSkill(t, filepath.Join(directory, "skills", "0"), name, "Card "+name)
		manifest := `{"name":"` + name + `","description":"Package","skills":[{"name":"` + name + `","description":"Card ` + name + `","path":"skills/0/SKILL.md"}]}`
		if err := os.WriteFile(filepath.Join(directory, "manifest.json"), []byte(manifest), 0o600); err != nil {
			t.Fatal(err)
		}
		record := `{"sha256":"` + strings.Repeat("0", 64) + `","size":1,"name":"` + name + `"}`
		if err := os.WriteFile(filepath.Join(directory, ".kk-studio-skill.json"), []byte(record), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	writeProductionSkill(t, filepath.Join(cwd, ".agents", "skills", "shared"), "shared", "Project shared")

	frames := invokeProductionCapability(t, underTest, "301", "agent.context", productionArguments(t, map[string]any{
		"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillIds": []string{shared, card}, "useProjectSkills": true,
	}))
	var details string
	for _, frame := range frames {
		if completed := frame.GetCompleted(); completed != nil {
			result := completed.GetResult()
			if result.GetError() {
				t.Fatalf("agent.context failed: %v", result)
			}
			details = result.GetDetailsJson()
		}
	}
	if details == "" {
		t.Fatalf("agent.context produced no completed details: %v", frames)
	}
	var got struct {
		Skills []struct {
			Name        string `json:"name"`
			Description string `json:"description"`
			Path        string `json:"path"`
		} `json:"skills"`
		Rules []json.RawMessage `json:"rules"`
	}
	if err := json.Unmarshal([]byte(details), &got); err != nil {
		t.Fatal(err)
	}
	wantSkills := []struct {
		Name        string `json:"name"`
		Description string `json:"description"`
		Path        string `json:"path"`
	}{
		{"shared", "Project shared", filepath.Join(cwd, ".agents", "skills", "shared", "SKILL.md")},
		{"card", "Card card", filepath.Join(underTest.dataDir, "skills", card, "skills", "0", "SKILL.md")},
	}
	if !reflect.DeepEqual(got.Skills, wantSkills) || len(got.Rules) != 0 {
		t.Fatalf("agent.context details = %s, want skills %#v", details, wantSkills)
	}
}

func writeProductionSkill(t *testing.T, directory, name, description string) {
	t.Helper()
	if err := os.MkdirAll(directory, 0o700); err != nil {
		t.Fatal(err)
	}
	content := "---\nname: " + name + "\ndescription: " + description + "\n---\n"
	if err := os.WriteFile(filepath.Join(directory, "SKILL.md"), []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}
