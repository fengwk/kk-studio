package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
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
	writeProductionSkill(t, filepath.Join(underTest.dataDir, "skills", "card"), "card", "Card")
	writeProductionSkill(t, filepath.Join(underTest.dataDir, "skills", "shared"), "shared", "Card shared")
	writeProductionSkill(t, filepath.Join(cwd, ".agents", "skills", "shared"), "shared", "Project shared")

	frames := invokeProductionCapability(t, underTest, "agent-context-card-root", "agent.context", productionArguments(t, map[string]any{
		"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{"shared", "card", "host"},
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
		Rules             []json.RawMessage `json:"rules"`
		MissingSkillNames []string          `json:"missingSkillNames"`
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
		{"card", "Card", filepath.Join(underTest.dataDir, "skills", "card", "SKILL.md")},
	}
	if !reflect.DeepEqual(got.Skills, wantSkills) || len(got.Rules) != 0 || !reflect.DeepEqual(got.MissingSkillNames, []string{"host"}) {
		t.Fatalf("agent.context details = %s, want skills %#v and missing [host]", details, wantSkills)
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
