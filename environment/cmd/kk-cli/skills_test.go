package main

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/skills"
)

func writeCLISkill(t *testing.T, root, rel, content string) {
	t.Helper()
	path := filepath.Join(root, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}

func TestSkillsCLIListAndDispatch(t *testing.T) {
	environments := t.TempDir()
	cardDir := filepath.Join(environments, e2eEnvironmentID)
	writeCLISkill(t, cardDir, "skills/manual/SKILL.md", "---\nname: Manual Skill\ndescription: Placed by hand\n---\n")
	writeCLISkill(t, cardDir, "skills/manual/data.txt", "data\n")

	var stdout, stderr bytes.Buffer
	err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	var result skills.Result
	if err := json.Unmarshal(stdout.Bytes(), &result); err != nil {
		t.Fatalf("invalid list output: %v (%s)", err, stdout.String())
	}
	if len(result.Items) != 1 || result.Items[0].Name != "Manual Skill" || result.Items[0].Status != skills.StatusLocal {
		t.Fatalf("list result = %#v", result.Items)
	}
	if strings.Contains(stdout.String(), cardDir) || stderr.Len() != 0 {
		t.Fatalf("unexpected output: stdout=%q stderr=%q", stdout.String(), stderr.String())
	}

	// A direct card directory is accepted as well as the environments root.
	stdout.Reset()
	stderr.Reset()
	err = runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", cardDir},
		strings.NewReader(""), &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(stdout.String(), `"Manual Skill"`) {
		t.Fatalf("direct card root list = %q", stdout.String())
	}

	// The main command router reaches the skills group.
	var routed bytes.Buffer
	if err := run(context.Background(), []string{"skills", "--env", e2eEnvironmentID, "list", "--card-root", cardDir}, &routed, nil); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(routed.String(), `"Manual Skill"`) {
		t.Fatalf("routed output = %q", routed.String())
	}
	var help bytes.Buffer
	if err := run(context.Background(), []string{"skills", "--help"}, &help, nil); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(help.String(), "--env <uuid> list") {
		t.Fatalf("skills help = %q", help.String())
	}
}

func TestSkillsCLIValidationAndUpdateAllNoop(t *testing.T) {
	environments := t.TempDir()
	cardDir := filepath.Join(environments, e2eEnvironmentID)
	if err := os.MkdirAll(cardDir, 0o700); err != nil {
		t.Fatal(err)
	}
	cases := [][]string{
		{"list", "--card-root", environments},
		{"--env", "not-a-uuid", "list", "--card-root", environments},
		{"--env", e2eEnvironmentID, "add", "example/skills", "--commit", strings.Repeat("a", 40), "--card-root", environments},
		{"--env", e2eEnvironmentID, "discover", "example/skills", "--unknown", "--card-root", environments},
		{"--env", e2eEnvironmentID, "update", "--card-root", environments},
		{"--env", e2eEnvironmentID, "remove", "--card-root", environments},
		{"--env", e2eEnvironmentID, "bogus", "--card-root", environments},
	}
	for _, args := range cases {
		var stdout, stderr bytes.Buffer
		if err := runSkills(context.Background(), args, strings.NewReader(""), &stdout, &stderr); err == nil {
			t.Fatalf("runSkills(%v) succeeded unexpectedly", args)
		}
	}

	var stdout, stderr bytes.Buffer
	err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "discover", "http://example.com/a", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr)
	if err == nil || skills.Code(err) != "REPOSITORY_INVALID" {
		t.Fatalf("discover invalid repository error = %v", err)
	}

	stdout.Reset()
	stderr.Reset()
	err = runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "update", "--all", "--yes", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	if strings.TrimSpace(stdout.String()) != `{"items":[]}` {
		t.Fatalf("update --all noop = %q", stdout.String())
	}
}

func TestSkillsCLIRemoveAndUpdateMissing(t *testing.T) {
	environments := t.TempDir()
	cardDir := filepath.Join(environments, e2eEnvironmentID)
	if err := os.MkdirAll(cardDir, 0o700); err != nil {
		t.Fatal(err)
	}
	manifest := `{
  "skills": [
    {
      "name": "Missing",
      "directory": "s-missing",
      "repository": "https://github.com/example/skills.git",
      "ref": "refs/heads/main",
      "path": "skills/missing",
      "commit": "` + strings.Repeat("a", 40) + `",
      "contentHash": "sha256:` + strings.Repeat("b", 64) + `"
    }
  ]
}
`
	if err := os.WriteFile(filepath.Join(cardDir, "skills.json"), []byte(manifest), 0o600); err != nil {
		t.Fatal(err)
	}
	// Explicit expected commit and hash skip interactive confirmation; the
	// missing local directory is still rejected by update before any network access.
	var stdout, stderr bytes.Buffer
	err := runSkills(context.Background(), []string{
		"--env", e2eEnvironmentID, "update", "Missing",
		"--commit", strings.Repeat("c", 40), "--expected", "sha256:" + strings.Repeat("b", 64),
		"--card-root", environments,
	}, strings.NewReader(""), &stdout, &stderr)
	if err == nil || skills.Code(err) != "SKILL_MISSING" {
		t.Fatalf("update missing error = %v", err)
	}

	// Remove with an explicit expected hash skips the prompt and removes the stale record.
	stdout.Reset()
	stderr.Reset()
	err = runSkills(context.Background(), []string{
		"--env", e2eEnvironmentID, "remove", "Missing",
		"--expected", "sha256:" + strings.Repeat("b", 64), "--card-root", environments,
	}, strings.NewReader(""), &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	var removed skills.Result
	if err := json.Unmarshal(stdout.Bytes(), &removed); err != nil {
		t.Fatalf("invalid remove output: %v (%s)", err, stdout.String())
	}
	if len(removed.Items) != 1 || removed.Items[0].Status != skills.StatusRemoved {
		t.Fatalf("remove result = %#v", removed.Items)
	}
	if stderr.Len() == 0 || !strings.Contains(stderr.String(), `"Missing"`) {
		t.Fatalf("remove preview missing: %q", stderr.String())
	}
	state, err := os.ReadFile(filepath.Join(cardDir, "skills.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(state), "Missing") {
		t.Fatalf("manifest still contains removed entry: %s", state)
	}
}

func TestSkillsCLIRemoveAllInteractiveConfirmation(t *testing.T) {
	environments := t.TempDir()
	cardDir := filepath.Join(environments, e2eEnvironmentID)
	if err := os.MkdirAll(cardDir, 0o700); err != nil {
		t.Fatal(err)
	}
	manifest := `{"skills":[{"name":"Missing","directory":"s-missing","repository":"https://github.com/example/skills.git","ref":"refs/heads/main","path":"skills/missing","commit":"` + strings.Repeat("a", 40) + `","contentHash":"sha256:` + strings.Repeat("b", 64) + `"}]}`
	if err := os.WriteFile(filepath.Join(cardDir, "skills.json"), []byte(manifest), 0o600); err != nil {
		t.Fatal(err)
	}
	var stdout, stderr bytes.Buffer
	err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "remove", "--all", "--card-root", environments},
		strings.NewReader("n\n"), &stdout, &stderr)
	if err == nil || !strings.Contains(err.Error(), "cancelled") {
		t.Fatalf("declined confirmation error = %v", err)
	}
	if stdout.Len() != 0 {
		t.Fatalf("declined removal wrote stdout: %q", stdout.String())
	}
	stdout.Reset()
	stderr.Reset()
	err = runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "remove", "--all", "--card-root", environments},
		strings.NewReader("yes\n"), &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	var result skills.Result
	if err := json.Unmarshal(stdout.Bytes(), &result); err != nil {
		t.Fatalf("invalid remove output: %v", err)
	}
	if len(result.Items) != 1 || result.Items[0].Status != skills.StatusRemoved {
		t.Fatalf("remove --all result = %#v", result.Items)
	}
}
