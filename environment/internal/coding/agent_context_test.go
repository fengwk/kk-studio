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

const agentSkillBytesLimit = 64 << 10

func TestAgentContextBuiltinRulePathValidation(t *testing.T) {
	cwd := t.TempDir()
	valid := func(paths any, fieldPresent bool) error {
		t.Helper()
		args := map[string]any{"cwd": cwd}
		if fieldPresent {
			args["builtinAgentsMdPaths"] = paths
		}
		wire, err := json.Marshal(args)
		if err != nil {
			t.Fatal(err)
		}
		_, err = decodeAgentContextArguments(wire)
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
	unknownField := map[string]any{
		"cwd": cwd, "builtinAgentsMdPaths": []string{}, "unknown": true,
	}
	wire, err := json.Marshal(unknownField)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := decodeAgentContextArguments(wire); err == nil {
		t.Fatal("unknown argument was accepted")
	}
}

func TestAgentContextBuiltinRuleResolutionOrderAndDuplicates(t *testing.T) {
	fixture := newAgentContextFixture(t)
	first := filepath.Join(fixture.home, "rules", "first.md")
	second := filepath.Join(fixture.home, "rules", "second.md")
	local := filepath.Join(fixture.cwd, "AGENTS.md")
	writeContextFile(t, first, "first\n")
	writeContextFile(t, second, "second\n")
	writeContextFile(t, local, "local\n")
	args := map[string]any{
		"cwd": fixture.cwd,
		"builtinAgentsMdPaths": []string{
			"${HOME}/rules/first.md",
			"${HOME}/rules/missing.md",
			"~/rules/../rules/first.md",
			"$HOME/rules/second.md",
		},
	}
	got := assertContextResult(t, fixture.invoke(args))
	want := []agentRule{{first, "first\n"}, {second, "second\n"}, {local, "local\n"}}
	if !reflect.DeepEqual(got.Rules, want) {
		t.Fatalf("rules = %#v, want ordered rules %#v", got.Rules, want)
	}
	for _, path := range []string{"~", "$HOME", "${HOME}"} {
		resolved, err := resolveAgentRulePath(fixture.home, path)
		if err != nil || resolved != fixture.home {
			t.Fatalf("resolveAgentRulePath(%q) = %q, %v; want home %q", path, resolved, err, fixture.home)
		}
	}
	backslashHomePath := `~\rules\first.md`
	if resolved, err := resolveAgentRulePath(fixture.home, backslashHomePath); err != nil || resolved != first {
		t.Fatalf("resolveAgentRulePath(%q) = %q, %v; want %q", backslashHomePath, resolved, err, first)
	}
}

func TestAgentContextProjectSkillsAndConfiguredRules(t *testing.T) {
	fixture := newAgentContextFixture(t)
	writeContextFile(t, contextSkillPath(fixture.home, "host-global"), "---\nname: host-only\ndescription: Host skill\n---\n")
	projectShared := contextSkillPath(fixture.cwd, "local-shared")
	writeContextFile(t, projectShared, "\ufeff---\r\nname: shared\r\ndescription: >-\r\n  Project\r\n  skill\r\n---\r\n# body\r\n")
	globalRule := filepath.Join(fixture.home, ".agents", "AGENTS.md")
	localRule := filepath.Join(fixture.cwd, "AGENTS.md")
	writeContextFile(t, globalRule, "global\n")
	writeContextFile(t, localRule, "")

	args := map[string]any{
		"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{globalRule},
	}
	got := assertContextResult(t, fixture.invoke(args))
	want := agentContextResult{
		Skills: []agentSkill{{"shared", "Project skill", projectShared}},
		Rules:  []agentRule{{globalRule, "global\n"}, {localRule, ""}},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("agent context = %#v, want %#v", got, want)
	}

	override := filepath.Join(t.TempDir(), "custom.md")
	writeContextFile(t, override, "override\n")
	got = assertContextResult(t, fixture.invoke(map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{override}}))
	want = agentContextResult{Skills: want.Skills, Rules: []agentRule{{override, "override\n"}, {localRule, ""}}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("agent context with override = %#v, want %#v", got, want)
	}
}

func TestAgentContextSkillsOnlyArgumentValidation(t *testing.T) {
	cwd := t.TempDir()
	for _, tc := range []struct {
		name    string
		value   any
		wantErr bool
	}{
		{"absent", nil, false},
		{"true", true, false},
		{"false", false, false},
		{"null", nil, true},
		{"string", "true", true},
		{"number", 1, true},
		{"object", map[string]any{}, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			args := map[string]any{"cwd": cwd, "builtinAgentsMdPaths": []string{}}
			if tc.name != "absent" {
				args["skillsOnly"] = tc.value
			}
			wire, err := json.Marshal(args)
			if err != nil {
				t.Fatal(err)
			}
			_, err = decodeAgentContextArguments(wire)
			if (err != nil) != tc.wantErr {
				t.Fatalf("decode error = %v, wantErr %v", err, tc.wantErr)
			}
		})
	}
	nullWire := json.RawMessage(`{"cwd":` + fmt.Sprintf("%q", cwd) + `,"builtinAgentsMdPaths":[],"skillsOnly":null}`)
	if _, err := decodeAgentContextArguments(nullWire); err == nil || !strings.Contains(err.Error(), "skillsOnly must be a boolean") {
		t.Fatalf("null skillsOnly error = %v", err)
	}
}

// A relative .agents symlink inside the project is confined to the opened root.
func TestAgentContextProjectAgentsSymlinkWithinRoot(t *testing.T) {
	fixture := newAgentContextFixture(t)
	writeContextFile(t, filepath.Join(fixture.cwd, "real-agents", "skills", "foo", "SKILL.md"), "---\nname: foo\ndescription: Foo\n---\n")
	symlinkContextPath(t, "real-agents", filepath.Join(fixture.cwd, ".agents"))
	got := assertContextResult(t, fixture.invoke(map[string]any{
		"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{},
	}))
	want := agentContextResult{
		Skills: []agentSkill{{"foo", "Foo", filepath.Join(fixture.cwd, ".agents", "skills", "foo", "SKILL.md")}},
		Rules:  []agentRule{},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("agent context = %#v, want %#v", got, want)
	}
}

// skillsOnly returns skill metadata without opening any rule file or requiring HOME.
func TestAgentContextSkillsOnlySkipsRules(t *testing.T) {
	fixture := newAgentContextFixture(t)
	projectSkill := contextSkillPath(fixture.cwd, "project")
	writeContextFile(t, projectSkill, "---\nname: project\ndescription: Project\n---\n")
	if err := os.Mkdir(filepath.Join(fixture.cwd, "AGENTS.md"), 0o700); err != nil {
		t.Fatal(err)
	}
	args := map[string]any{
		"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{"~/.agents/AGENTS.md"},
		"skillsOnly": true,
	}
	got := assertContextResult(t, fixture.invoke(args))
	want := agentContextResult{
		Skills: []agentSkill{{"project", "Project", projectSkill}},
		Rules:  []agentRule{},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("skills-only context = %#v, want %#v", got, want)
	}
	for _, key := range []string{"HOME", "USERPROFILE"} {
		if err := os.Unsetenv(key); err != nil {
			t.Fatal(err)
		}
	}
	got = assertContextResult(t, fixture.invoke(args))
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("skills-only context without HOME = %#v, want %#v", got, want)
	}
	args["skillsOnly"] = false
	assertContextError(t, fixture.invoke(args), "daemon user home directory is unavailable")
}

// Confinement applies both to child directories and to their SKILL.md files.
func TestAgentContextSkillLinks(t *testing.T) {
	for _, link := range []string{"directory", "file", "relative within root"} {
		t.Run(link, func(t *testing.T) {
			fixture := newAgentContextFixture(t)
			external := filepath.Join(fixture.cwd, "outside", "SKILL.md")
			writeContextFile(t, external, "---\nname: linked\ndescription: Linked skill\n---\n")
			path := contextSkillPath(fixture.cwd, "linked")
			target := filepath.Join("..", "..", "..", "outside", "SKILL.md")
			if link == "directory" {
				path = filepath.Dir(path)
				target = filepath.Join("..", "..", "outside")
			} else if link == "relative within root" {
				writeContextFile(t, filepath.Join(fixture.cwd, ".agents", "skills", "metadata.md"), "---\nname: linked\ndescription: Local\n---\n")
				target = filepath.Join("..", "metadata.md")
			}
			if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
				t.Fatal(err)
			}
			symlinkContextPath(t, target, path)
			got, logs := invokeWithAgentContextLogs(t, fixture.invoke, map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}})
			if link == "relative within root" {
				resolved := assertContextResult(t, got)
				if !reflect.DeepEqual(resolved.Skills, []agentSkill{{"linked", "Local", path}}) {
					t.Fatalf("in-root link did not resolve: %#v", resolved)
				}
			} else {
				resolved := assertContextResult(t, got)
				if len(resolved.Skills) != 0 {
					t.Fatalf("out-of-root link should be omitted: %#v", resolved)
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

// A skill root that escapes its project directory is an error rather
// than an empty result.
func TestAgentContextEscapingSkillRoots(t *testing.T) {
	for root, want := range map[string]string{
		"project agents": "open skill directory",
		"project skills": "open skill directory",
	} {
		t.Run(root, func(t *testing.T) {
			fixture := newAgentContextFixture(t)
			outside := t.TempDir()
			writeContextFile(t, filepath.Join(outside, "escaped", "SKILL.md"), "---\nname: escaped\ndescription: Escaped\n---\n")
			args := map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}}
			switch root {
			case "project agents":
				symlinkContextPath(t, outside, filepath.Join(fixture.cwd, ".agents"))
			case "project skills":
				if err := os.MkdirAll(filepath.Join(fixture.cwd, ".agents"), 0o700); err != nil {
					t.Fatal(err)
				}
				symlinkContextPath(t, outside, filepath.Join(fixture.cwd, ".agents", "skills"))
			}
			assertContextError(t, fixture.invoke(args), want)
		})
	}
}

// Broken skill entries are diagnosed without suppressing valid skills or rules.
func TestAgentContextBadSkillEntriesAreDiagnosticOnly(t *testing.T) {
	fixture := newAgentContextFixture(t)
	validSkill := contextSkillPath(fixture.cwd, "valid")
	brokenLink := contextSkillPath(fixture.cwd, "broken-link")
	unreadableSkill := contextSkillPath(fixture.cwd, "unreadable")
	rule := filepath.Join(fixture.cwd, "AGENTS.md")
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

	result, logs := invokeWithAgentContextLogs(t, fixture.invoke, map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}})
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
	fixture := newAgentContextFixture(t)
	symlinkContextPath(t, "missing", filepath.Join(fixture.home, ".agents"))
	assertContextError(t, fixture.invoke(map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{filepath.Join(fixture.home, ".agents", "AGENTS.md")}}), "read rule file")
}

// Missing HOME is an error rather than a fallback to the process working directory.
func TestAgentContextMissingHome(t *testing.T) {
	fixture := newAgentContextFixture(t)
	for _, key := range []string{"HOME", "USERPROFILE"} {
		if err := os.Unsetenv(key); err != nil {
			t.Fatal(err)
		}
	}
	assertContextError(t, fixture.invoke(map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}}), "daemon user home directory is unavailable")
}

// An absolute cwd must still identify an existing directory on the daemon host.
func TestAgentContextInvalidWorkingDirectory(t *testing.T) {
	fixture := newAgentContextFixture(t)
	file := filepath.Join(fixture.cwd, "file")
	writeContextFile(t, file, "not a directory")
	for _, path := range []string{filepath.Join(fixture.cwd, "missing"), file} {
		assertContextError(t, fixture.invoke(map[string]any{"cwd": path, "builtinAgentsMdPaths": []string{}}), "open project directory")
	}
}

// Invalid YAML is omitted and logged.
func TestAgentContextRejectsInvalidFrontMatter(t *testing.T) {
	for _, tc := range []struct {
		name, frontMatter, want string
	}{
		{"syntax", "name: one\ndescription: [unterminated\n", "invalid YAML front matter"},
		{"multiple documents", "name: one\ndescription: First\n...\n--- # second document\nname: two\ndescription: Second\n", "YAML front matter must contain exactly one document"},
		{"invalid name", "name: " + strings.Repeat("a", 129) + "\ndescription: One\n", "1-128 Unicode code points"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fixture := newAgentContextFixture(t)
			path := contextSkillPath(fixture.cwd, "one")
			writeContextFile(t, path, "---\n"+tc.frontMatter+"---\n")
			result, logs := invokeWithAgentContextLogs(t, fixture.invoke, map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}})
			got := assertContextResult(t, result)
			if len(got.Skills) != 0 {
				t.Fatalf("invalid skill was returned: %#v", got)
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
		setup func(t *testing.T, fixture agentContextFixture, args map[string]any)
	}{
		{"skill bytes", fmt.Sprintf("exceeds %d bytes", agentSkillBytesLimit), func(t *testing.T, fixture agentContextFixture, _ map[string]any) {
			writeContextFile(t, contextSkillPath(fixture.cwd, "one"), strings.Repeat("x", agentSkillBytesLimit+1))
		}},
		{"skill count", "exceeds 128 skills", func(t *testing.T, fixture agentContextFixture, _ map[string]any) {
			for i := 0; i <= 128; i++ {
				name := fmt.Sprintf("skill-%03d", i)
				writeContextFile(t, contextSkillPath(fixture.cwd, name), "---\nname: "+name+"\ndescription: Test\n---\n")
			}
		}},
		{"directory entries", "exceeds 512 directory entries", func(t *testing.T, fixture agentContextFixture, _ map[string]any) {
			for i := 0; i <= 512; i++ {
				writeContextFile(t, filepath.Join(fixture.cwd, ".agents", "skills", fmt.Sprintf("entry-%04d", i), "note.txt"), "x")
			}
		}},
		{"rule bytes", "exceeds 32768 bytes", func(t *testing.T, fixture agentContextFixture, _ map[string]any) {
			writeContextFile(t, filepath.Join(fixture.cwd, "AGENTS.md"), strings.Repeat("x", maxAgentRuleBytes+1))
		}},
		{"non-file rule", "not a regular file", func(t *testing.T, fixture agentContextFixture, _ map[string]any) {
			if err := os.Mkdir(filepath.Join(fixture.cwd, "AGENTS.md"), 0o700); err != nil {
				t.Fatal(err)
			}
		}},
		{"missing configured rule", "", func(_ *testing.T, fixture agentContextFixture, args map[string]any) {
			args["builtinAgentsMdPaths"] = []string{filepath.Join(fixture.cwd, "custom.md")}
		}},
		{"removed selection", "unknown agent.context argument", func(_ *testing.T, _ agentContextFixture, args map[string]any) {
			args["skillIds"] = nil
		}},
		{"removed project skill toggle", "unknown agent.context argument", func(_ *testing.T, _ agentContextFixture, args map[string]any) {
			args["useProjectSkills"] = false
		}},
		{"relative cwd", "cwd must be an absolute path", func(_ *testing.T, _ agentContextFixture, args map[string]any) {
			args["cwd"] = "."
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fixture := newAgentContextFixture(t)
			args := map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}}
			tc.setup(t, fixture, args)
			if tc.name == "skill bytes" {
				result, logs := invokeWithAgentContextLogs(t, fixture.invoke, args)
				got := assertContextResult(t, result)
				if len(got.Skills) != 0 {
					t.Fatalf("oversized skill was not omitted: %#v", got)
				}
				assertAgentSkillLog(t, logs, "read", contextSkillPath(fixture.cwd, "one"), tc.want)
				return
			}
			result := fixture.invoke(args)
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

func TestAgentContextCacheInvalidation(t *testing.T) {
	fixture := newAgentContextFixture(t)
	skill := contextSkillPath(fixture.cwd, "one")
	rule := filepath.Join(fixture.cwd, "AGENTS.md")
	writeContextFile(t, skill, "---\nname: one\ndescription: old\n---\n")
	writeContextFile(t, rule, "old")
	args := map[string]any{"cwd": fixture.cwd, "builtinAgentsMdPaths": []string{}}
	first := assertContextResult(t, fixture.invoke(args))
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
	got := assertContextResult(t, fixture.invoke(args))
	if !reflect.DeepEqual(got.Skills, []agentSkill{{"one", "new", skill}}) || !reflect.DeepEqual(got.Rules, []agentRule{{rule, "new"}}) {
		t.Fatalf("updated context = %#v", got)
	}
	for _, path := range []string{skill, rule} {
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
	}
	got = assertContextResult(t, fixture.invoke(args))
	if !reflect.DeepEqual(got.Skills, []agentSkill{}) || !reflect.DeepEqual(got.Rules, []agentRule{}) {
		t.Fatalf("context after removal = %#v", got)
	}
}

type agentContextFixture struct {
	home   string
	cwd    string
	invoke func(map[string]any) runtime.CapabilityResult
}

func newAgentContextFixture(t *testing.T) agentContextFixture {
	t.Helper()
	home, cwd := t.TempDir(), t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	execute := (Provider{}).Capabilities()["agent.context"]
	return agentContextFixture{home: home, cwd: cwd, invoke: func(args map[string]any) runtime.CapabilityResult {
		t.Helper()
		result, err := execute(t.Context(), runtime.CapabilityCall{InvocationID: "agent-context", Arguments: mustJSON(args)}, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		return result
	}}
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
	for _, key := range []string{"skills", "rules"} {
		if _, exists := fields[key]; !exists {
			t.Fatalf("agent context details omit %q: %s", key, result.Details)
		}
	}
	if len(fields) != 2 {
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
