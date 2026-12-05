package coding

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	goruntime "runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/runtime"
)

// The front-matter name (not the directory name) selects the skill, and cwd wins.
func TestAgentContextSelection(t *testing.T) {
	home, cwd, invoke := agentContextFixture(t)
	writeContextFile(t, contextSkillPath(home, "global-shared"), "---\nname: shared\ndescription: User skill\n---\n")
	user := contextSkillPath(home, "user-only")
	writeContextFile(t, user, "---\nname: user\ndescription: 'User: only'\n---")
	project := contextSkillPath(cwd, "local-shared")
	writeContextFile(t, project, "\ufeff---\r\nname: shared\r\ndescription: >-\r\n  Project\r\n  skill\r\n---\r\n# body\r\n")
	globalRule := filepath.Join(home, ".agents", "AGENTS.md")
	localRule := filepath.Join(cwd, "AGENTS.md")
	writeContextFile(t, globalRule, "global\n")
	writeContextFile(t, localRule, "")

	got := assertContextResult(t, invoke(map[string]any{"cwd": cwd, "skillNames": []string{"user", "missing", "shared"}}))
	want := agentContextResult{
		Skills: []agentSkill{{"user", "User: only", user}, {"shared", "Project skill", project}},
		Rules:  []agentRule{{globalRule, "global\n"}, {localRule, ""}}, MissingSkillNames: []string{"missing"},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("agent context = %#v, want %#v", got, want)
	}

	override := filepath.Join(t.TempDir(), "custom.md")
	writeContextFile(t, override, "override\n")
	got = assertContextResult(t, invoke(map[string]any{"cwd": cwd, "skillNames": []string{}, "builtinAgentsMdPath": override}))
	want = agentContextResult{[]agentSkill{}, []agentRule{{override, "override\n"}, {localRule, ""}}, []string{}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("agent context with override = %#v, want %#v", got, want)
	}
}

// Confinement applies both to child directories and to their SKILL.md files.
func TestAgentContextSkillLinks(t *testing.T) {
	for _, link := range []string{"directory", "file", "relative within root"} {
		t.Run(link, func(t *testing.T) {
			_, cwd, invoke := agentContextFixture(t)
			external := filepath.Join(cwd, "outside", "SKILL.md")
			writeContextFile(t, external, "---\nname: linked\ndescription: Linked skill\n---\n")
			path := contextSkillPath(cwd, "linked")
			target := filepath.Join("..", "..", "..", "outside", "SKILL.md")
			if link == "directory" {
				path = filepath.Dir(path)
				target = filepath.Join("..", "..", "outside")
			} else if link == "relative within root" {
				writeContextFile(t, filepath.Join(cwd, ".agents", "skills", "metadata.md"), "---\nname: linked\ndescription: Local\n---\n")
				target = filepath.Join("..", "metadata.md")
			}
			if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
				t.Fatal(err)
			}
			symlinkContextPath(t, target, path)
			got := invoke(map[string]any{"cwd": cwd, "skillNames": []string{"linked"}})
			if link == "relative within root" {
				resolved := assertContextResult(t, got)
				if !reflect.DeepEqual(resolved.Skills, []agentSkill{{"linked", "Local", path}}) {
					t.Fatalf("in-root link did not resolve: %#v", resolved)
				}
			} else {
				assertContextError(t, got, "linked")
			}
		})
	}
}

// An installed but broken global rules location is not an absent default file.
func TestAgentContextDanglingGlobalRulesDirectory(t *testing.T) {
	home, cwd, invoke := agentContextFixture(t)
	symlinkContextPath(t, "missing", filepath.Join(home, ".agents"))
	assertContextError(t, invoke(map[string]any{"cwd": cwd, "skillNames": []string{}}), "read rule file")
}

// Missing HOME is an error rather than a fallback to the process working directory.
func TestAgentContextMissingHome(t *testing.T) {
	_, cwd, invoke := agentContextFixture(t)
	for _, key := range []string{"HOME", "USERPROFILE"} {
		if err := os.Unsetenv(key); err != nil {
			t.Fatal(err)
		}
	}
	assertContextError(t, invoke(map[string]any{"cwd": cwd, "skillNames": []string{}}), "daemon user home directory is unavailable")
}

// An absolute cwd must still identify an existing directory on the daemon host.
func TestAgentContextInvalidWorkingDirectory(t *testing.T) {
	_, cwd, invoke := agentContextFixture(t)
	file := filepath.Join(cwd, "file")
	writeContextFile(t, file, "not a directory")
	for _, path := range []string{filepath.Join(cwd, "missing"), file} {
		assertContextError(t, invoke(map[string]any{"cwd": path, "skillNames": []string{}}), "open project directory")
	}
}

// Neither invalid YAML nor a valid first document followed by another document is usable.
func TestAgentContextRejectsInvalidFrontMatter(t *testing.T) {
	for _, tc := range []struct {
		name, frontMatter, want string
	}{
		{"syntax", "name: one\ndescription: [unterminated\n", "invalid YAML front matter"},
		{"multiple documents", "name: one\ndescription: First\n...\n--- # second document\nname: two\ndescription: Second\n", "YAML front matter must contain exactly one document"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, cwd, invoke := agentContextFixture(t)
			writeContextFile(t, contextSkillPath(cwd, "one"), "---\n"+tc.frontMatter+"---\n")
			assertContextError(t, invoke(map[string]any{"cwd": cwd, "skillNames": []string{"one"}}), tc.want)
		})
	}
}

// Oversized sources and failed rule reads never produce a successful partial context.
func TestAgentContextLimitsAndReadFailures(t *testing.T) {
	for _, tc := range []struct {
		name  string
		want  string
		setup func(t *testing.T, cwd string, args map[string]any)
	}{
		{"skill bytes", "exceeds 65536 bytes", func(t *testing.T, cwd string, _ map[string]any) {
			writeContextFile(t, contextSkillPath(cwd, "one"), strings.Repeat("x", maxAgentSkillBytes+1))
		}},
		{"skill count", "exceeds 128 skills", func(t *testing.T, cwd string, _ map[string]any) {
			for i := 0; i <= maxAgentSkills; i++ {
				name := fmt.Sprintf("skill-%03d", i)
				writeContextFile(t, contextSkillPath(cwd, name), "---\nname: "+name+"\ndescription: Test\n---\n")
			}
		}},
		{"rule bytes", "exceeds 32768 bytes", func(t *testing.T, cwd string, _ map[string]any) {
			writeContextFile(t, filepath.Join(cwd, "AGENTS.md"), strings.Repeat("x", maxAgentRuleBytes+1))
		}},
		{"non-file rule", "not a regular file", func(t *testing.T, cwd string, _ map[string]any) {
			if err := os.Mkdir(filepath.Join(cwd, "AGENTS.md"), 0o700); err != nil {
				t.Fatal(err)
			}
		}},
		{"missing configured rule", "custom.md", func(_ *testing.T, cwd string, args map[string]any) {
			args["builtinAgentsMdPath"] = filepath.Join(cwd, "custom.md")
		}},
		{"invalid selection", "skillNames must be an array", func(_ *testing.T, _ string, args map[string]any) {
			args["skillNames"] = nil
		}},
		{"relative cwd", "cwd must be an absolute path", func(_ *testing.T, _ string, args map[string]any) {
			args["cwd"] = "."
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, cwd, invoke := agentContextFixture(t)
			args := map[string]any{"cwd": cwd, "skillNames": []string{"one"}}
			tc.setup(t, cwd, args)
			assertContextError(t, invoke(args), tc.want)
		})
	}
}

// Reuse the installed executor: even a same-size edit with restored mtime invalidates
// parsed metadata. Removal must also restore user-scope precedence on the next call.
func TestAgentContextCacheInvalidation(t *testing.T) {
	home, cwd, invoke := agentContextFixture(t)
	skill := contextSkillPath(cwd, "one")
	fallback := contextSkillPath(home, "one")
	rule := filepath.Join(cwd, "AGENTS.md")
	writeContextFile(t, fallback, "---\nname: one\ndescription: global\n---\n")
	writeContextFile(t, skill, "---\nname: one\ndescription: old\n---\n")
	writeContextFile(t, rule, "old")
	args := map[string]any{"cwd": cwd, "skillNames": []string{"one"}}
	first := assertContextResult(t, invoke(args))
	if !reflect.DeepEqual(first.Skills, []agentSkill{{"one", "old", skill}}) || !reflect.DeepEqual(first.Rules, []agentRule{{rule, "old"}}) {
		t.Fatalf("initial context = %#v", first)
	}
	for path, content := range map[string]string{skill: "---\nname: one\ndescription: new\n---\n", rule: "new"} {
		previous, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		writeContextFile(t, path, content)
		if err := os.Chtimes(path, previous.ModTime(), previous.ModTime()); err != nil {
			t.Fatal(err)
		}
	}
	got := assertContextResult(t, invoke(args))
	if !reflect.DeepEqual(got.Skills, []agentSkill{{"one", "new", skill}}) || !reflect.DeepEqual(got.Rules, []agentRule{{rule, "new"}}) {
		t.Fatalf("updated context = %#v", got)
	}
	for _, path := range []string{skill, rule} {
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
	}
	got = assertContextResult(t, invoke(args))
	if !reflect.DeepEqual(got.Skills, []agentSkill{{"one", "global", fallback}}) || !reflect.DeepEqual(got.Rules, []agentRule{}) {
		t.Fatalf("context after removal = %#v", got)
	}
}

func agentContextFixture(t *testing.T) (home, cwd string, invoke func(map[string]any) runtime.CapabilityResult) {
	t.Helper()
	home, cwd = t.TempDir(), t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	execute := (Provider{}).Capabilities()["agent.context"]
	return home, cwd, func(args map[string]any) runtime.CapabilityResult {
		t.Helper()
		result, err := execute(t.Context(), runtime.CapabilityCall{InvocationID: "agent-context", Arguments: mustJSON(args)}, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		return result
	}
}

func contextSkillPath(root, directory string) string {
	return filepath.Join(root, ".agents", "skills", directory, "SKILL.md")
}

func symlinkContextPath(t *testing.T, target, path string) {
	t.Helper()
	if err := os.Symlink(target, path); err != nil {
		if goruntime.GOOS == "windows" {
			t.Skipf("symlinks unavailable: %v", err)
		}
		t.Fatal(err)
	}
}

func writeContextFile(t *testing.T, path, content string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}

func assertContextResult(t *testing.T, result runtime.CapabilityResult) agentContextResult {
	t.Helper()
	if result.Error || len(result.Contents) != 0 {
		t.Fatalf("unexpected capability result: %+v", result)
	}
	var got agentContextResult
	if err := json.Unmarshal(result.Details, &got); err != nil {
		t.Fatal(err)
	}
	return got
}

func assertContextError(t *testing.T, result runtime.CapabilityResult, want string) {
	t.Helper()
	if !result.Error || len(result.Contents) != 1 || !strings.Contains(result.Contents[0].Text, want) {
		t.Fatalf("capability result = %+v, want error containing %q", result, want)
	}
}
