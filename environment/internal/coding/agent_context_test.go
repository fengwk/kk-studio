package coding

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"reflect"
	goruntime "runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

func TestAgentContextBuiltinRulePathValidation(t *testing.T) {
	cwd := t.TempDir()
	valid := func(paths any, fieldPresent bool) error {
		t.Helper()
		args := map[string]any{"cwd": cwd, "skillNames": []string{}}
		if fieldPresent {
			args["builtinAgentsMdPaths"] = paths
		}
		wire, err := json.Marshal(args)
		if err != nil {
			t.Fatal(err)
		}
		_, _, _, err = decodeAgentContextArguments(wire)
		return err
	}
	maximum := make([]string, maxAgentRulePaths)
	for i := range maximum {
		maximum[i] = filepath.Join(cwd, fmt.Sprintf("rule-%d.md", i))
	}
	for _, tc := range []struct {
		name    string
		paths   any
		present bool
		wantErr bool
	}{
		{"empty list", []string{}, true, false},
		{"maximum list", maximum, true, false},
		{"missing", nil, false, true},
		{"null", nil, true, true},
		{"too many", make([]string, maxAgentRulePaths+1), true, true},
		{"blank", []string{"  "}, true, true},
		{"relative", []string{"rules.md"}, true, true},
		{"duplicate", []string{filepath.Join(cwd, "rule.md"), filepath.Join(cwd, "rule.md")}, true, true},
		{"control", []string{filepath.Join(cwd, "bad\u0085name")}, true, true},
		{"utf16 max", []string{"/" + strings.Repeat("😀", 2047) + "x"}, true, false},
		{"utf16 over max", []string{"/" + strings.Repeat("😀", 2048)}, true, true},
		{"POSIX absolute", []string{"/tmp/rules.md"}, true, false},
		{"Windows drive absolute", []string{`C:\rules\AGENTS.md`}, true, false},
		{"Windows UNC absolute", []string{`\\server\share\AGENTS.md`}, true, false},
		{"UNC without share", []string{`\\server`}, true, true},
		{"UNC without server", []string{`\\\share\AGENTS.md`}, true, true},
		{"tilde home", []string{"~/.agents/AGENTS.md"}, true, false},
		{"bare tilde", []string{"~"}, true, false},
		{"bare HOME", []string{"$HOME"}, true, false},
		{"bare braced HOME", []string{"${HOME}"}, true, false},
		{"HOME slash", []string{"$HOME/.agents/AGENTS.md"}, true, false},
		{"braced HOME slash", []string{"${HOME}/.agents/AGENTS.md"}, true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			err := valid(tc.paths, tc.present)
			if (err != nil) != tc.wantErr {
				t.Fatalf("decode error = %v, wantErr %v", err, tc.wantErr)
			}
		})
	}
	aliasArgs := map[string]any{
		"cwd": cwd, "skillNames": []string{}, "builtinAgentsMdPath": filepath.Join(cwd, "rule.md"),
	}
	wire, err := json.Marshal(aliasArgs)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := decodeAgentContextArguments(wire); err == nil {
		t.Fatal("legacy singular alias was accepted")
	}
}

func TestAgentContextBuiltinRuleResolutionOrderAndDuplicates(t *testing.T) {
	home, cwd, invoke := agentContextFixture(t)
	first := filepath.Join(home, "rules", "first.md")
	second := filepath.Join(home, "rules", "second.md")
	local := filepath.Join(cwd, "AGENTS.md")
	writeContextFile(t, first, "first\n")
	writeContextFile(t, second, "second\n")
	writeContextFile(t, local, "local\n")
	args := map[string]any{
		"cwd":        cwd,
		"skillNames": []string{},
		"builtinAgentsMdPaths": []string{
			"${HOME}/rules/first.md",
			"${HOME}/rules/missing.md",
			"~/rules/../rules/first.md",
			"$HOME/rules/second.md",
		},
	}
	got := assertContextResult(t, invoke(args))
	want := []agentRule{{first, "first\n"}, {second, "second\n"}, {local, "local\n"}}
	if !reflect.DeepEqual(got.Rules, want) {
		t.Fatalf("rules = %#v, want ordered rules %#v", got.Rules, want)
	}
	for _, path := range []string{"~", "$HOME", "${HOME}"} {
		resolved, err := resolveAgentRulePath(home, path)
		if err != nil || resolved != home {
			t.Fatalf("resolveAgentRulePath(%q) = %q, %v; want home %q", path, resolved, err, home)
		}
	}
	backslashHomePath := `~\rules\first.md`
	if resolved, err := resolveAgentRulePath(home, backslashHomePath); err != nil || resolved != first {
		t.Fatalf("resolveAgentRulePath(%q) = %q, %v; want %q", backslashHomePath, resolved, err, first)
	}
}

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

	got := assertContextResult(t, invoke(map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{globalRule}, "skillNames": []string{"user", "missing", "shared"}}))
	want := agentContextResult{
		Skills: []agentSkill{{"user", "User: only", user}, {"shared", "Project skill", project}},
		Rules:  []agentRule{{globalRule, "global\n"}, {localRule, ""}}, MissingSkillNames: []string{"missing"},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("agent context = %#v, want %#v", got, want)
	}

	override := filepath.Join(t.TempDir(), "custom.md")
	writeContextFile(t, override, "override\n")
	got = assertContextResult(t, invoke(map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{override}, "skillNames": []string{}}))
	want = agentContextResult{Skills: []agentSkill{}, Rules: []agentRule{{override, "override\n"}, {localRule, ""}}, MissingSkillNames: []string{}}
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
			got, logs := invokeWithAgentContextLogs(t, invoke, map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{"linked"}})
			if link == "relative within root" {
				resolved := assertContextResult(t, got)
				if !reflect.DeepEqual(resolved.Skills, []agentSkill{{"linked", "Local", path}}) {
					t.Fatalf("in-root link did not resolve: %#v", resolved)
				}
			} else {
				resolved := assertContextResult(t, got)
				if len(resolved.Skills) != 0 || !reflect.DeepEqual(resolved.MissingSkillNames, []string{"linked"}) {
					t.Fatalf("out-of-root link should be omitted and reported missing: %#v", resolved)
				}
				operation := "resolve"
				if link == "file" {
					operation = "read"
				}
				assertAgentSkillLog(t, logs, operation, path, "")
			}
		})
	}
}

// Broken skill entries are diagnosed without suppressing valid skills or rules.
func TestAgentContextBadSkillEntriesAreDiagnosticOnly(t *testing.T) {
	_, cwd, invoke := agentContextFixture(t)
	validSkill := contextSkillPath(cwd, "valid")
	brokenLink := contextSkillPath(cwd, "broken-link")
	unreadableSkill := contextSkillPath(cwd, "unreadable")
	rule := filepath.Join(cwd, "AGENTS.md")
	writeContextFile(t, validSkill, "---\nname: valid\ndescription: Available\n---\n")
	writeContextFile(t, rule, "keep running\n")
	if err := os.MkdirAll(filepath.Dir(unreadableSkill), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(unreadableSkill, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Dir(brokenLink), 0o700); err != nil {
		t.Fatal(err)
	}
	symlinkContextPath(t, "missing-target", brokenLink)

	result, logs := invokeWithAgentContextLogs(t, invoke, map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{"valid"}})
	got := assertContextResult(t, result)
	if !reflect.DeepEqual(got.Skills, []agentSkill{{"valid", "Available", validSkill}}) {
		t.Fatalf("skills = %#v, want valid skill despite broken entries", got.Skills)
	}
	if !reflect.DeepEqual(got.Rules, []agentRule{{rule, "keep running\n"}}) {
		t.Fatalf("rules = %#v, want project rule despite broken entries", got.Rules)
	}
	if len(logs) != 2 {
		t.Fatalf("agent skill warnings = %#v, want warnings for both broken entries", logs)
	}
	assertAgentSkillLog(t, logs, "read", brokenLink, "")
	assertAgentSkillLog(t, logs, "read", unreadableSkill, "not a regular file")
}

// A configured rule path through a dangling directory is a read failure, not a missing file.
func TestAgentContextDanglingGlobalRulesDirectory(t *testing.T) {
	home, cwd, invoke := agentContextFixture(t)
	symlinkContextPath(t, "missing", filepath.Join(home, ".agents"))
	assertContextError(t, invoke(map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{filepath.Join(home, ".agents", "AGENTS.md")}, "skillNames": []string{}}), "read rule file")
}

// Missing HOME is an error rather than a fallback to the process working directory.
func TestAgentContextMissingHome(t *testing.T) {
	_, cwd, invoke := agentContextFixture(t)
	for _, key := range []string{"HOME", "USERPROFILE"} {
		if err := os.Unsetenv(key); err != nil {
			t.Fatal(err)
		}
	}
	assertContextError(t, invoke(map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{}}), "daemon user home directory is unavailable")
}

// An absolute cwd must still identify an existing directory on the daemon host.
func TestAgentContextInvalidWorkingDirectory(t *testing.T) {
	_, cwd, invoke := agentContextFixture(t)
	file := filepath.Join(cwd, "file")
	writeContextFile(t, file, "not a directory")
	for _, path := range []string{filepath.Join(cwd, "missing"), file} {
		assertContextError(t, invoke(map[string]any{"cwd": path, "builtinAgentsMdPaths": []string{}, "skillNames": []string{}}), "open project directory")
	}
}

// Invalid YAML is omitted and logged while remaining an ordinary missing skill.
func TestAgentContextRejectsInvalidFrontMatter(t *testing.T) {
	for _, tc := range []struct {
		name, frontMatter, want string
	}{
		{"syntax", "name: one\ndescription: [unterminated\n", "invalid YAML front matter"},
		{"multiple documents", "name: one\ndescription: First\n...\n--- # second document\nname: two\ndescription: Second\n", "YAML front matter must contain exactly one document"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, cwd, invoke := agentContextFixture(t)
			path := contextSkillPath(cwd, "one")
			writeContextFile(t, path, "---\n"+tc.frontMatter+"---\n")
			result, logs := invokeWithAgentContextLogs(t, invoke, map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{"one"}})
			got := assertContextResult(t, result)
			if len(got.Skills) != 0 || !reflect.DeepEqual(got.MissingSkillNames, []string{"one"}) {
				t.Fatalf("invalid skill was returned or not reported missing: %#v", got)
			}
			assertAgentSkillLog(t, logs, "parse", path, tc.want)
		})
	}
}

// Context limits remain enforced; a bad skill file is diagnosed without failing the call.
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
		{"missing configured rule", "", func(_ *testing.T, cwd string, args map[string]any) {
			args["builtinAgentsMdPaths"] = []string{filepath.Join(cwd, "custom.md")}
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
			args := map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{"one"}}
			tc.setup(t, cwd, args)
			if tc.name == "skill bytes" {
				result, logs := invokeWithAgentContextLogs(t, invoke, args)
				got := assertContextResult(t, result)
				if len(got.Skills) != 0 || !reflect.DeepEqual(got.MissingSkillNames, []string{"one"}) {
					t.Fatalf("oversized skill was not omitted: %#v", got)
				}
				assertAgentSkillLog(t, logs, "read", contextSkillPath(cwd, "one"), tc.want)
				return
			}
			result := invoke(args)
			if tc.name == "missing configured rule" {
				got := assertContextResult(t, result)
				if len(got.Rules) != 0 {
					t.Fatalf("missing configured rule was returned: %#v", got.Rules)
				}
				return
			}
			assertContextError(t, result, tc.want)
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
	args := map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}, "skillNames": []string{"one"}}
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

func invokeWithAgentContextLogs(t *testing.T, invoke func(map[string]any) runtime.CapabilityResult, args map[string]any) (runtime.CapabilityResult, []map[string]any) {
	t.Helper()
	var output bytes.Buffer
	previous := slog.Default()
	slog.SetDefault(slog.New(slog.NewJSONHandler(&output, nil)))
	defer slog.SetDefault(previous)
	result := invoke(args)
	var records []map[string]any
	decoder := json.NewDecoder(&output)
	for {
		record := make(map[string]any)
		if err := decoder.Decode(&record); err != nil {
			if err == io.EOF {
				break
			}
			t.Fatalf("decode captured slog record: %v", err)
		}
		records = append(records, record)
	}
	return result, records
}

func assertAgentSkillLog(t *testing.T, records []map[string]any, operation, path, errorText string) {
	t.Helper()
	for _, record := range records {
		if record["level"] == "WARN" && record["msg"] == "agent skill entry ignored" && record["operation"] == operation && record["path"] == path && strings.Contains(fmt.Sprint(record["error"]), errorText) {
			return
		}
	}
	t.Fatalf("slog records %#v do not include warning for operation=%q path=%q error containing %q", records, operation, path, errorText)
}

func assertContextResult(t *testing.T, result runtime.CapabilityResult) agentContextResult {
	t.Helper()
	if result.Error || len(result.Contents) != 0 {
		t.Fatalf("unexpected capability result: %+v", result)
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(result.Details, &fields); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"skills", "rules", "missingSkillNames"} {
		if _, exists := fields[key]; !exists {
			t.Fatalf("agent context details omit %q: %s", key, result.Details)
		}
	}
	if len(fields) != 3 {
		t.Fatalf("agent context details contain unexpected fields: %s", result.Details)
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
