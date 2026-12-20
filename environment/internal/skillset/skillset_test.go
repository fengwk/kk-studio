package skillset

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	goruntime "runtime"
	"strings"
	"testing"
)

func TestScanReturnsValidSkillsInDirectoryOrder(t *testing.T) {
	root := t.TempDir()
	writeSkill(t, root, "b-directory", "---\nname: zeta\ndescription: Last\n---\n")
	writeSkill(t, root, "a-directory", "\ufeff---\r\nname: alpha\r\ndescription: >-\r\n  First\r\n  skill\r\n---\r\n# body\r\n")
	files, err := Scan(root)
	if err != nil {
		t.Fatal(err)
	}
	want := []File{
		{Name: "alpha", Description: "First skill", Location: filepath.Join(root, "a-directory", "SKILL.md")},
		{Name: "zeta", Description: "Last", Location: filepath.Join(root, "b-directory", "SKILL.md")},
	}
	if fmt.Sprintf("%#v", files) != fmt.Sprintf("%#v", want) {
		t.Fatalf("Scan(%q) = %#v, want %#v", root, files, want)
	}
	again, err := Scan(root)
	if err != nil {
		t.Fatal(err)
	}
	if fmt.Sprintf("%#v", again) != fmt.Sprintf("%#v", want) {
		t.Fatalf("repeated Scan(%q) = %#v, want stable %#v", root, again, want)
	}
}

func TestValidName(t *testing.T) {
	for _, name := range []string{
		"review", "Git Helper", "制图", "Mixed CASE", "a  b",
		strings.Repeat("a", maxSkillNameCodePoints),
		strings.Repeat("😀", maxSkillNameCodePoints),
	} {
		if !ValidName(name) {
			t.Errorf("ValidName(%q) = false, want true", name)
		}
	}
	for _, name := range []string{
		"", " ", " review", "review ", "re\nview", "re\tview", "re\u0085view", "re\u2028view", "re\u2029view",
		strings.Repeat("a", maxSkillNameCodePoints+1),
		strings.Repeat("😀", maxSkillNameCodePoints+1),
		string([]byte{0xff}),
	} {
		if ValidName(name) {
			t.Errorf("ValidName(%q) = true, want false", name)
		}
	}
}

func TestParse(t *testing.T) {
	file, err := Parse([]byte("\ufeff---\r\nname: 'Git Helper'\r\ndescription: >-\r\n  Helps\r\n  with git\r\n---\r\n# body\r\n"))
	if err != nil {
		t.Fatal(err)
	}
	want := File{Name: "Git Helper", Description: "Helps with git"}
	if file != want {
		t.Fatalf("Parse = %#v, want %#v", file, want)
	}
	for _, tc := range []struct {
		name string
		data []byte
		want string
	}{
		{"oversized", []byte(strings.Repeat("x", maxSkillBytes+1)), fmt.Sprintf("exceeds %d bytes", maxSkillBytes)},
		{"invalid UTF-8", []byte{0xff, 0xfe}, "not valid UTF-8"},
		{"missing front matter", []byte("name: one\n"), "missing YAML front matter"},
		{"name too long", []byte("---\nname: " + strings.Repeat("a", maxSkillNameCodePoints+1) + "\ndescription: One\n---\n"), "1-128 Unicode code points"},
		{"name control", []byte("---\nname: \"one\\nbreak\"\ndescription: One\n---\n"), "1-128 Unicode code points"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := Parse(tc.data); err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("Parse error = %v, want containing %q", err, tc.want)
			}
		})
	}
}

func TestScanRootStaysConfinedAfterSymlinkRetarget(t *testing.T) {
	project, outsideParent := t.TempDir(), t.TempDir()
	writeSkill(t, filepath.Join(project, "real-agents", "skills"), "inside", "---\nname: inside\ndescription: Inside\n---\n")
	writeSkill(t, filepath.Join(outsideParent, "skills"), "outside", "---\nname: outside\ndescription: Outside\n---\n")
	symlinkOrSkip(t, "real-agents", filepath.Join(project, ".agents"))
	projectRoot, err := os.OpenRoot(project)
	if err != nil {
		t.Fatal(err)
	}
	defer projectRoot.Close()
	agents, err := projectRoot.OpenRoot(".agents")
	if err != nil {
		t.Fatal(err)
	}
	defer agents.Close()
	skills, err := agents.OpenRoot("skills")
	if err != nil {
		t.Fatal(err)
	}
	defer skills.Close()
	if err := os.Remove(filepath.Join(project, ".agents")); err != nil {
		t.Fatal(err)
	}
	symlinkOrSkip(t, outsideParent, filepath.Join(project, ".agents"))
	files, err := ScanRoot(skills)
	if err != nil {
		t.Fatal(err)
	}
	want := []File{{Name: "inside", Description: "Inside", Location: filepath.Join(project, ".agents", "skills", "inside", "SKILL.md")}}
	if fmt.Sprintf("%#v", files) != fmt.Sprintf("%#v", want) {
		t.Fatalf("ScanRoot after symlink retarget = %#v, want confined %#v", files, want)
	}
}

func TestScanMissingRootAndValidation(t *testing.T) {
	missing := filepath.Join(t.TempDir(), "missing")
	files, err := Scan(missing)
	if err != nil || len(files) != 0 {
		t.Fatalf("Scan(missing) = %#v, %v; want empty", files, err)
	}
	if _, err := Scan("relative/skills"); err == nil {
		t.Fatal("relative skill root was accepted")
	}
	file := filepath.Join(t.TempDir(), "file")
	if err := os.WriteFile(file, []byte("not a directory"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Scan(file); err == nil {
		t.Fatal("file skill root was accepted")
	}
	if _, err := ScanRoot(nil); err == nil {
		t.Fatal("nil skill root was accepted")
	}
}

func TestScanConfinesRootAndEntryLinks(t *testing.T) {
	parent, outside := t.TempDir(), t.TempDir()
	writeSkill(t, outside, "outside", "---\nname: outside\ndescription: Outside\n---\n")
	if err := os.Symlink(outside, filepath.Join(parent, "skills")); err != nil {
		if goruntime.GOOS == "windows" {
			t.Skipf("symlinks unavailable: %v", err)
		}
		t.Fatal(err)
	}
	if _, err := Scan(filepath.Join(parent, "skills")); err == nil {
		t.Fatal("escaping skill root link was accepted")
	}

	root := t.TempDir()
	writeSkill(t, root, "valid", "---\nname: valid\ndescription: Valid\n---\n")
	if err := os.WriteFile(filepath.Join(root, "metadata.md"), []byte("---\nname: inside\ndescription: Inside\n---\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	writeSkill(t, outside, "linked-directory", "---\nname: outside-dir\ndescription: Outside\n---\n")
	writeSkill(t, outside, "linked-file", "---\nname: outside-file\ndescription: Outside\n---\n")
	if err := os.MkdirAll(filepath.Join(root, "inside-directory"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join("..", "metadata.md"), filepath.Join(root, "inside-directory", "SKILL.md")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(outside, "linked-directory"), filepath.Join(root, "escaping-directory")); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(root, "escaping-file"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(outside, "linked-file", "SKILL.md"), filepath.Join(root, "escaping-file", "SKILL.md")); err != nil {
		t.Fatal(err)
	}
	files, logs := scanWithLogs(t, root)
	want := map[string]string{"inside": "Inside", "valid": "Valid"}
	if len(files) != len(want) {
		t.Fatalf("Scan files = %#v, want %v", files, want)
	}
	for _, file := range files {
		if want[file.Name] != file.Description {
			t.Fatalf("unexpected skill %#v, want descriptions %v", file, want)
		}
		if !filepath.IsAbs(file.Location) || filepath.Base(file.Location) != "SKILL.md" {
			t.Fatalf("skill location = %q, want absolute SKILL.md path", file.Location)
		}
	}
	if len(logs) != 2 {
		t.Fatalf("Scan logs = %#v, want only the escaping entries", logs)
	}
	assertDiagnostic(t, logs, "resolve", filepath.Join(root, "escaping-directory"), "")
	assertDiagnostic(t, logs, "read", filepath.Join(root, "escaping-file", "SKILL.md"), "")
}

func TestScanDiagnosesInvalidEntries(t *testing.T) {
	root := t.TempDir()
	writeSkill(t, root, "valid", "---\nname: valid\ndescription: Valid\n---\n")
	cases := []struct {
		directory string
		content   []byte
		operation string
		want      string
	}{
		{"missing-front-matter", []byte("name: one\n"), "parse", "missing YAML front matter"},
		{"unterminated", []byte("---\nname: one\ndescription: One\n"), "parse", "unterminated YAML front matter"},
		{"invalid-yaml", []byte("---\nname: one\ndescription: [unterminated\n---\n"), "parse", "invalid YAML front matter"},
		{"multiple-documents", []byte("---\nname: one\ndescription: First\n...\n--- # second\nname: two\ndescription: Second\n---\n"), "parse", "exactly one document"},
		{"non-string-name", []byte("---\nname: 1\ndescription: One\n---\n"), "parse", "non-blank name and description strings"},
		{"blank-description", []byte("---\nname: one\ndescription: '  '\n---\n"), "parse", "non-blank name and description strings"},
		{"invalid-utf8", []byte{0xff, 0xfe}, "read", "not valid UTF-8"},
		{"oversized", []byte(strings.Repeat("x", maxSkillBytes+1)), "read", fmt.Sprintf("exceeds %d bytes", maxSkillBytes)},
		{"name-too-long", []byte("---\nname: " + strings.Repeat("a", maxSkillNameCodePoints+1) + "\ndescription: One\n---\n"), "parse", "1-128 Unicode code points"},
		{"name-control", []byte("---\nname: \"one\\nbreak\"\ndescription: One\n---\n"), "parse", "1-128 Unicode code points"},
	}
	for _, tc := range cases {
		path := filepath.Join(root, tc.directory, "SKILL.md")
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, tc.content, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	directorySkill := filepath.Join(root, "directory-skill", "SKILL.md")
	if err := os.MkdirAll(directorySkill, 0o700); err != nil {
		t.Fatal(err)
	}
	files, logs := scanWithLogs(t, root)
	if len(files) != 1 || files[0].Name != "valid" {
		t.Fatalf("Scan files = %#v, want only valid skill", files)
	}
	for _, tc := range cases {
		assertDiagnostic(t, logs, tc.operation, filepath.Join(root, tc.directory, "SKILL.md"), tc.want)
	}
	assertDiagnostic(t, logs, "read", directorySkill, "not a regular file")
}

func TestScanDuplicateNamesKeepFirstDirectory(t *testing.T) {
	root := t.TempDir()
	first := filepath.Join(root, "a-first", "SKILL.md")
	second := filepath.Join(root, "b-second", "SKILL.md")
	writeSkill(t, root, "a-first", "---\nname: duplicate\ndescription: First\n---\n")
	writeSkill(t, root, "b-second", "---\nname: duplicate\ndescription: Second\n---\n")
	files, logs := scanWithLogs(t, root)
	want := []File{{Name: "duplicate", Description: "First", Location: first}}
	if fmt.Sprintf("%#v", files) != fmt.Sprintf("%#v", want) {
		t.Fatalf("Scan files = %#v, want %#v", files, want)
	}
	assertDiagnostic(t, logs, "duplicate", second, "duplicate skill name")
}

func TestScanRootLimits(t *testing.T) {
	t.Run("directory entries", func(t *testing.T) {
		root := t.TempDir()
		for index := 0; index <= maxEntries; index++ {
			path := filepath.Join(root, fmt.Sprintf("entry-%04d", index))
			if err := os.MkdirAll(path, 0o700); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := Scan(root); err == nil || !strings.Contains(err.Error(), fmt.Sprintf("exceeds %d directory entries", maxEntries)) {
			t.Fatalf("Scan error = %v, want directory entry limit", err)
		}
	})
	t.Run("skills", func(t *testing.T) {
		root := t.TempDir()
		for index := 0; index <= maxSkills; index++ {
			name := fmt.Sprintf("skill-%03d", index)
			writeSkill(t, root, name, "---\nname: "+name+"\ndescription: Test\n---\n")
		}
		if _, err := Scan(root); err == nil || !strings.Contains(err.Error(), fmt.Sprintf("exceeds %d skills", maxSkills)) {
			t.Fatalf("Scan error = %v, want skill limit", err)
		}
	})
}

func TestScanCacheUsesContentAndInvalidatesEdits(t *testing.T) {
	firstRoot, secondRoot := t.TempDir(), t.TempDir()
	content := "---\nname: one\ndescription: old\n---\n"
	writeSkill(t, firstRoot, "one", content)
	writeSkill(t, secondRoot, "one", content)
	firstPath := filepath.Join(firstRoot, "one", "SKILL.md")
	secondPath := filepath.Join(secondRoot, "one", "SKILL.md")
	for root, location := range map[string]string{firstRoot: firstPath, secondRoot: secondPath} {
		files, err := Scan(root)
		if err != nil {
			t.Fatal(err)
		}
		if len(files) != 1 || files[0].Location != location {
			t.Fatalf("Scan(%q) reused a stale location: %#v", root, files)
		}
	}
	previous, err := os.Stat(firstPath)
	if err != nil {
		t.Fatal(err)
	}
	writeSkill(t, firstRoot, "one", "---\nname: one\ndescription: new\n---\n")
	if err := os.Chtimes(firstPath, previous.ModTime(), previous.ModTime()); err != nil {
		t.Fatal(err)
	}
	files, err := Scan(firstRoot)
	if err != nil {
		t.Fatal(err)
	}
	if len(files) != 1 || files[0].Description != "new" {
		t.Fatalf("same-size same-mtime edit was not re-parsed: %#v", files)
	}
}

func TestMetadataCacheIsBounded(t *testing.T) {
	metadataCache.mu.Lock()
	metadataCache.entries = nil
	metadataCache.mu.Unlock()
	for index := 0; index < 2*maxSkills+5; index++ {
		data := []byte(fmt.Sprintf("---\nname: skill-%d\ndescription: Description\n---\n", index))
		if _, err := parseMetadata(data); err != nil {
			t.Fatal(err)
		}
	}
	metadataCache.mu.Lock()
	size := len(metadataCache.entries)
	metadataCache.mu.Unlock()
	if size > 2*maxSkills {
		t.Fatalf("metadata cache entries = %d, want at most %d", size, 2*maxSkills)
	}
}

func symlinkOrSkip(t *testing.T, target, path string) {
	t.Helper()
	if err := os.Symlink(target, path); err != nil {
		if goruntime.GOOS == "windows" {
			t.Skipf("symlinks unavailable: %v", err)
		}
		t.Fatal(err)
	}
}

func writeSkill(t *testing.T, root, directory, content string) {
	t.Helper()
	path := filepath.Join(root, directory, "SKILL.md")
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}

func scanWithLogs(t *testing.T, root string) ([]File, []map[string]any) {
	t.Helper()
	var output bytes.Buffer
	previous := slog.Default()
	slog.SetDefault(slog.New(slog.NewJSONHandler(&output, nil)))
	defer slog.SetDefault(previous)
	files, err := Scan(root)
	if err != nil {
		t.Fatal(err)
	}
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
	return files, records
}

func assertDiagnostic(t *testing.T, records []map[string]any, operation, path, errorText string) {
	t.Helper()
	for _, record := range records {
		if record["level"] == "WARN" && record["msg"] == "agent skill entry ignored" && record["operation"] == operation && record["path"] == path && strings.Contains(fmt.Sprint(record["error"]), errorText) {
			return
		}
	}
	t.Fatalf("slog records %#v do not include warning for operation=%q path=%q error containing %q", records, operation, path, errorText)
}
