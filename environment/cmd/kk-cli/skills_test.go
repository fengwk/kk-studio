package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/skills"
)

func newCLISkillsStore(t *testing.T) (string, string) {
	t.Helper()
	base := t.TempDir()
	storeRoot := filepath.Join(base, "environments")
	cardDir := filepath.Join(storeRoot, e2eEnvironmentID)
	for _, dir := range []string{base, storeRoot, cardDir} {
		if err := native.EnsurePrivateDirectory(dir); err != nil {
			t.Fatal(err)
		}
	}
	return storeRoot, cardDir
}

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
	environments, cardDir := newCLISkillsStore(t)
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

	// --card-root is the parent store, matching daemon semantics; a direct card
	// directory is not a store root and must not be inferred from its contents.
	stdout.Reset()
	stderr.Reset()
	err = runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", cardDir},
		strings.NewReader(""), &stdout, &stderr)
	if err == nil {
		t.Fatalf("direct card root was accepted as a store root: %q", stdout.String())
	}
	if _, statErr := os.Stat(filepath.Join(cardDir, e2eEnvironmentID)); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatalf("direct card root created a nested card directory: %v", statErr)
	}

	// The main command router reaches the skills group.
	var routed bytes.Buffer
	if err := run(context.Background(), []string{"skills", "--env", e2eEnvironmentID, "list", "--card-root", environments}, &routed, nil); err != nil {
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
	environments, _ := newCLISkillsStore(t)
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
	environments, cardDir := newCLISkillsStore(t)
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
	environments, cardDir := newCLISkillsStore(t)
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

func TestSkillsCLICardRootIsParentStore(t *testing.T) {
	environments, cardDir := newCLISkillsStore(t)
	writeCLISkill(t, cardDir, "skills/manual/SKILL.md", "---\nname: Manual Skill\ndescription: Card skill\n---\n")
	// Decoys directly under the parent store must never be selected for --env.
	writeCLISkill(t, environments, "skills/decoy/SKILL.md", "---\nname: Store Decoy\ndescription: Must be ignored\n---\n")
	if err := os.WriteFile(filepath.Join(environments, "skills.json"), []byte(`{"skills":[]}`), 0o600); err != nil {
		t.Fatal(err)
	}

	var stdout, stderr bytes.Buffer
	err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(stdout.String(), `"Manual Skill"`) || strings.Contains(stdout.String(), "Store Decoy") {
		t.Fatalf("parent store list = %q", stdout.String())
	}
}

func TestSkillsCLICoordinatesInstallAndDaemonLocks(t *testing.T) {
	environments, cardDir := newCLISkillsStore(t)
	writeCLISkill(t, cardDir, "skills/manual/SKILL.md", "---\nname: Manual Skill\ndescription: Card skill\n---\n")

	// A running daemon holds daemon.lock for its lifetime; CLI management uses
	// install.lock + skills.lock and must still work alongside it.
	daemonLock, err := native.AcquireDirectoryLock(cardDir, native.DaemonLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	defer daemonLock.Close()

	var stdout, stderr bytes.Buffer
	if err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr); err != nil {
		t.Fatalf("skills list while daemon lock is held: %v", err)
	}

	installLock, err := native.AcquireDirectoryLock(environments, native.InstallLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	stdout.Reset()
	stderr.Reset()
	err = runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr)
	if err == nil || !strings.Contains(err.Error(), "another local environment operation is in progress") {
		t.Fatalf("skills list with install.lock held = %v", err)
	}
	if err := installLock.Close(); err != nil {
		t.Fatal(err)
	}

	stdout.Reset()
	stderr.Reset()
	if err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", environments},
		strings.NewReader(""), &stdout, &stderr); err != nil {
		t.Fatal(err)
	}
	probe, err := native.AcquireDirectoryLock(environments, native.InstallLockFileName)
	if err != nil {
		t.Fatalf("CLI did not release install.lock: %v", err)
	}
	if err := probe.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestSkillsCLIRejectsUnverifiedStoreWithoutChangingPermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("POSIX permission bits are required")
	}
	t.Run("loose store root", func(t *testing.T) {
		base := t.TempDir()
		storeRoot := filepath.Join(base, "environments")
		cardDir := filepath.Join(storeRoot, e2eEnvironmentID)
		for _, dir := range []string{storeRoot, cardDir} {
			if err := os.Mkdir(dir, 0o755); err != nil {
				t.Fatal(err)
			}
			if err := os.Chmod(dir, 0o755); err != nil {
				t.Fatal(err)
			}
		}
		var stdout, stderr bytes.Buffer
		err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", storeRoot},
			strings.NewReader(""), &stdout, &stderr)
		if err == nil {
			t.Fatal("loose store root was accepted")
		}
		info, statErr := os.Stat(storeRoot)
		if statErr != nil {
			t.Fatal(statErr)
		}
		if info.Mode().Perm() != 0o755 {
			t.Fatalf("store root permissions changed to %o", info.Mode().Perm())
		}
		if _, statErr := os.Stat(filepath.Join(storeRoot, native.InstallLockFileName)); !errors.Is(statErr, os.ErrNotExist) {
			t.Fatalf("unverified store root received install.lock: %v", statErr)
		}
	})
	t.Run("loose card directory", func(t *testing.T) {
		storeRoot, cardDir := newCLISkillsStore(t)
		if err := os.Chmod(cardDir, 0o755); err != nil {
			t.Fatal(err)
		}
		var stdout, stderr bytes.Buffer
		err := runSkills(context.Background(), []string{"--env", e2eEnvironmentID, "list", "--card-root", storeRoot},
			strings.NewReader(""), &stdout, &stderr)
		if err == nil {
			t.Fatal("loose card directory was accepted")
		}
		info, statErr := os.Stat(cardDir)
		if statErr != nil {
			t.Fatal(statErr)
		}
		if info.Mode().Perm() != 0o755 {
			t.Fatalf("card directory permissions changed to %o", info.Mode().Perm())
		}
	})
}
