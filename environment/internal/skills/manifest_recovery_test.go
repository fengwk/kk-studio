package skills

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	git "github.com/go-git/go-git/v5"
)

func writeCardFile(t *testing.T, cardRoot, rel, content string) {
	t.Helper()
	writeFixtureFile(t, cardRoot, rel, content, 0o600)
}

func TestListLocalDiagnosticsAndManifestCorruption(t *testing.T) {
	t.Run("local entries", func(t *testing.T) {
		cardRoot := newTestCardRoot(t)
		writeFixtureSkill(t, cardRoot, "skills/manual", "Manual", "Valid local skill", map[string]string{"a.txt": "a\n"})
		writeFixtureSkill(t, cardRoot, "skills/manual2", "Manual", "Duplicate local name", nil)
		writeFixtureFile(t, cardRoot, "skills/broken/SKILL.md", "not front matter\n", 0o644)
		writeFixtureFile(t, cardRoot, "skills/empty/readme.txt", "no skill\n", 0o644)
		writeFixtureFile(t, cardRoot, "skills/stray.txt", "stray\n", 0o644)
		if err := os.Symlink("manual", filepath.Join(cardRoot, "skills", "linked")); err != nil {
			t.Fatal(err)
		}
		raw, err := Execute(context.Background(), cardRoot, []byte(`{"action":"list"}`))
		requireNoError(t, err)
		if strings.Contains(string(raw), cardRoot) {
			t.Fatalf("list leaked host path: %s", raw)
		}
		var result Result
		requireNoError(t, json.Unmarshal(raw, &result))
		manual := Item{}
		for _, item := range result.Items {
			if item.Name == "Manual" && item.Status == StatusLocal {
				manual = item
			}
		}
		if manual.Status != StatusLocal || manual.Description != "Valid local skill" {
			t.Fatalf("manual item = %#v", manual)
		}
		if len(result.Items) != 5 {
			t.Fatalf("items = %#v", result.Items)
		}
		statuses := map[string]int{}
		for _, item := range result.Items {
			statuses[item.Status]++
		}
		if statuses[StatusLocal] != 1 || statuses[StatusInvalid] != 4 {
			t.Fatalf("statuses = %v (%#v)", statuses, result.Items)
		}
	})

	t.Run("corrupt top level", func(t *testing.T) {
		cardRoot := newTestCardRoot(t)
		writeCardFile(t, cardRoot, "skills.json", `{`)
		_, err := Execute(context.Background(), cardRoot, []byte(`{"action":"list"}`))
		requireErrorCode(t, err, "MANIFEST_INVALID")
		_, err = Execute(context.Background(), cardRoot, []byte(`{"action":"remove","names":["A"],"expected":{"A":"sha256:`+strings.Repeat("a", 64)+`"}}`))
		requireErrorCode(t, err, "MANIFEST_INVALID")
		raw, err := os.ReadFile(filepath.Join(cardRoot, "skills.json"))
		requireNoError(t, err)
		if string(raw) != `{` {
			t.Fatalf("corrupt manifest was rewritten: %q", raw)
		}
	})

	t.Run("unknown field", func(t *testing.T) {
		cardRoot := newTestCardRoot(t)
		writeCardFile(t, cardRoot, "skills.json", `{"skills":[],"extra":true}`)
		_, err := Execute(context.Background(), cardRoot, []byte(`{"action":"list"}`))
		requireErrorCode(t, err, "MANIFEST_INVALID")
	})

	t.Run("invalid entry is diagnosed but blocks writes", func(t *testing.T) {
		cardRoot := newTestCardRoot(t)
		manifest := `{"skills":[{"name":"Bad","directory":"s-bad","repository":"http://example.com/a.git","ref":"refs/heads/main","path":"skills/x","commit":"` + strings.Repeat("a", 40) + `","contentHash":"sha256:` + strings.Repeat("b", 64) + `"}]}`
		writeCardFile(t, cardRoot, "skills.json", manifest)
		result, err := executeJSON(t, context.Background(), cardRoot, Request{Action: "list"})
		requireNoError(t, err)
		bad := requireItem(t, result, "Bad")
		if bad.Status != StatusInvalid {
			t.Fatalf("invalid item = %#v", bad)
		}
		for _, request := range []Request{
			{Action: "add", Repository: "example/skills", Commit: strings.Repeat("a", 40), Names: []string{"A"}},
			{Action: "update", Names: []string{"Bad"}, Commit: strings.Repeat("a", 40), Expected: map[string]string{"Bad": "sha256:" + strings.Repeat("b", 64)}},
			{Action: "remove", Names: []string{"Bad"}, Expected: map[string]string{"Bad": "sha256:" + strings.Repeat("b", 64)}},
		} {
			_, err := executeJSON(t, context.Background(), cardRoot, request)
			requireErrorCode(t, err, "MANIFEST_INVALID")
		}
		checked, err := executeJSON(t, context.Background(), cardRoot, Request{Action: "check"})
		requireNoError(t, err)
		if len(checked.Items) != 1 || checked.Items[0].Name != "Bad" || checked.Items[0].Status != StatusInvalid {
			t.Fatalf("check diagnostics = %#v", checked.Items)
		}
		raw, err := os.ReadFile(filepath.Join(cardRoot, "skills.json"))
		requireNoError(t, err)
		if string(raw) != manifest {
			t.Fatalf("invalid manifest was rewritten: %q", raw)
		}
	})

	t.Run("duplicate manifest entries", func(t *testing.T) {
		cardRoot := newTestCardRoot(t)
		entry := `{"name":"Same","directory":"s-one","repository":"https://github.com/example/skills.git","ref":"refs/heads/main","path":"a","commit":"` + strings.Repeat("a", 40) + `","contentHash":"sha256:` + strings.Repeat("b", 64) + `"}`
		duplicate := strings.Replace(entry, "s-one", "s-two", 1)
		writeCardFile(t, cardRoot, "skills.json", `{"skills":[`+entry+`,`+duplicate+`]}`)
		result, err := executeJSON(t, context.Background(), cardRoot, Request{Action: "list"})
		requireNoError(t, err)
		invalid := 0
		for _, item := range result.Items {
			if item.Status == StatusInvalid {
				invalid++
			}
		}
		if invalid != 2 {
			t.Fatalf("duplicate items = %#v", result.Items)
		}
	})
}

func installTestSkill(t *testing.T, repo *git.Repository, dir, repository, name string) (string, ManifestEntry, Item) {
	t.Helper()
	writeFixtureSkill(t, dir, "skills/alpha", name, "Alpha description", map[string]string{"file.txt": "old\n"})
	commit := commitFixture(t, repo, "initial")
	useTestRemote(t, repository, repo)
	cardRoot := newTestCardRoot(t)
	result, err := executeJSON(t, context.Background(), cardRoot, Request{
		Action: "add", Repository: repository, Ref: "refs/heads/main", Commit: commit.String(), Names: []string{name},
	})
	requireNoError(t, err)
	item := requireItem(t, result, name)
	state, err := readManifestForTest(cardRoot)
	requireNoError(t, err)
	if len(state.entries) != 1 {
		t.Fatalf("manifest = %#v", state.entries)
	}
	return cardRoot, state.entries[0], item
}

func TestTransactionRecovery(t *testing.T) {
	repo, dir := newFixtureRepo(t, "main")
	const repository = "https://github.com/example/recovery.git"
	cardRoot, entry, installed := installTestSkill(t, repo, dir, repository, "Alpha")
	ctx := context.Background()

	beforeRaw, err := os.ReadFile(filepath.Join(cardRoot, "skills.json"))
	requireNoError(t, err)
	skillDir := filepath.Join(cardRoot, "skills", entry.Directory)
	backupDir := filepath.Join(cardRoot, ".skills-txn", "old-"+entry.Directory)
	stagedDir := filepath.Join(cardRoot, ".skills-txn", "new-"+entry.Directory)
	intentPath := filepath.Join(cardRoot, ".skills-txn", "intent.json")

	resetOld := func(t *testing.T) {
		t.Helper()
		requireNoError(t, os.RemoveAll(filepath.Join(cardRoot, ".skills-txn")))
		writeCardFile(t, cardRoot, "skills.json", string(beforeRaw))
		writeFixtureFile(t, cardRoot, filepath.ToSlash(filepath.Join("skills", entry.Directory, "SKILL.md")),
			skillMarkdownForTest("Alpha", "Alpha description"), 0o600)
		writeFixtureFile(t, cardRoot, filepath.ToSlash(filepath.Join("skills", entry.Directory, "file.txt")), "old\n", 0o600)
	}

	stageNew := func(t *testing.T) (string, []byte) {
		t.Helper()
		requireNoError(t, os.MkdirAll(stagedDir, 0o700))
		writeFixtureFile(t, stagedDir, "SKILL.md", skillMarkdownForTest("Alpha", "Alpha description"), 0o600)
		writeFixtureFile(t, stagedDir, "file.txt", "new\n", 0o600)
		newHash, _, err := hashDirectoryPath(stagedDir)
		requireNoError(t, err)
		updated := entry
		updated.ContentHash = newHash
		updated.Commit = strings.Repeat("c", 40)
		after, err := encodeManifest([]ManifestEntry{updated})
		requireNoError(t, err)
		before := string(beforeRaw)
		card, err := openCard(cardRoot)
		requireNoError(t, err)
		err = writeIntent(card, txnIntent{
			Version: txnVersion, Operation: "update", Directory: entry.Directory,
			Before: &before, After: string(after), HasOld: true, HasNew: true,
			OldContentHash: entry.ContentHash, NewContentHash: newHash,
		})
		card.close()
		requireNoError(t, err)
		return newHash, after
	}

	t.Run("uncommitted after backup", func(t *testing.T) {
		resetOld(t)
		_, _ = stageNew(t)
		requireNoError(t, os.Rename(skillDir, backupDir))
		files, err := ScanCard(ctx, cardRoot)
		requireNoError(t, err)
		if len(files) != 1 || files[0].Name != "Alpha" {
			t.Fatalf("turn observed uncommitted skill: %v", files)
		}
		result, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
		requireNoError(t, err)
		alpha := requireItem(t, result, "Alpha")
		if alpha.Status != StatusInstalled || alpha.ContentHash != installed.ContentHash {
			t.Fatalf("restored item = %#v", alpha)
		}
		data, err := os.ReadFile(filepath.Join(skillDir, "file.txt"))
		requireNoError(t, err)
		if string(data) != "old\n" {
			t.Fatalf("old content was not restored: %q", data)
		}
		if _, err := os.Stat(intentPath); !os.IsNotExist(err) {
			t.Fatalf("intent still exists: %v", err)
		}
		if _, err := os.Stat(stagedDir); !os.IsNotExist(err) {
			t.Fatalf("staged directory still exists: %v", err)
		}
	})

	t.Run("uncommitted after new publish", func(t *testing.T) {
		resetOld(t)
		_, _ = stageNew(t)
		requireNoError(t, os.Rename(skillDir, backupDir))
		requireNoError(t, os.Rename(stagedDir, skillDir))
		result, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
		requireNoError(t, err)
		alpha := requireItem(t, result, "Alpha")
		if alpha.ContentHash != installed.ContentHash || alpha.Status != StatusInstalled {
			t.Fatalf("restored item = %#v", alpha)
		}
		data, err := os.ReadFile(filepath.Join(skillDir, "file.txt"))
		requireNoError(t, err)
		if string(data) != "old\n" {
			t.Fatalf("old content was not restored: %q", data)
		}
	})

	t.Run("committed cleanup", func(t *testing.T) {
		resetOld(t)
		newHash, after := stageNew(t)
		requireNoError(t, os.Rename(skillDir, backupDir))
		requireNoError(t, os.Rename(stagedDir, skillDir))
		writeCardFile(t, cardRoot, "skills.json", string(after))
		result, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
		requireNoError(t, err)
		alpha := requireItem(t, result, "Alpha")
		if alpha.ContentHash != newHash || alpha.Status != StatusInstalled {
			t.Fatalf("committed item = %#v", alpha)
		}
		data, err := os.ReadFile(filepath.Join(skillDir, "file.txt"))
		requireNoError(t, err)
		if string(data) != "new\n" {
			t.Fatalf("new content missing: %q", data)
		}
		if _, err := os.Stat(backupDir); !os.IsNotExist(err) {
			t.Fatalf("backup still exists: %v", err)
		}
		if _, err := os.Stat(intentPath); !os.IsNotExist(err) {
			t.Fatalf("intent still exists: %v", err)
		}
	})

	t.Run("ambiguous manifest", func(t *testing.T) {
		resetOld(t)
		_, _ = stageNew(t)
		writeCardFile(t, cardRoot, "skills.json", `{"skills":[]}`)
		_, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
		requireErrorCode(t, err, "RECOVERY_AMBIGUOUS")
		if _, err := os.Stat(intentPath); err != nil {
			t.Fatalf("ambiguous recovery removed intent: %v", err)
		}
		if _, err := os.Stat(stagedDir); err != nil {
			t.Fatalf("ambiguous recovery removed staged directory: %v", err)
		}
	})

	t.Run("corrupt intent", func(t *testing.T) {
		resetOld(t)
		writeCardFile(t, cardRoot, ".skills-txn/intent.json", `{bad`)
		_, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
		requireErrorCode(t, err, "RECOVERY_AMBIGUOUS")
		if _, err := os.Stat(intentPath); err != nil {
			t.Fatalf("corrupt intent was removed: %v", err)
		}
	})

	t.Run("uncommitted add removes new directory", func(t *testing.T) {
		resetOld(t)
		newEntry := entry
		newEntry.Name = "Beta"
		newEntry.Directory = "s-" + strings.Repeat("b", 32)
		newDir := filepath.Join(cardRoot, "skills", newEntry.Directory)
		writeFixtureFile(t, newDir, "SKILL.md", skillMarkdownForTest("Beta", "Beta description"), 0o600)
		newHash, _, err := hashDirectoryPath(newDir)
		requireNoError(t, err)
		newEntry.ContentHash = newHash
		after, err := encodeManifest([]ManifestEntry{entry, newEntry})
		requireNoError(t, err)
		before := string(beforeRaw)
		card, err := openCard(cardRoot)
		requireNoError(t, err)
		err = writeIntent(card, txnIntent{
			Version: txnVersion, Operation: "add", Directory: newEntry.Directory,
			Before: &before, After: string(after), HasOld: false, HasNew: true,
			NewContentHash: newHash,
		})
		card.close()
		requireNoError(t, err)
		result, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
		requireNoError(t, err)
		if len(result.Items) != 1 || result.Items[0].Name != "Alpha" {
			t.Fatalf("add recovery list = %#v", result.Items)
		}
		if _, err := os.Stat(newDir); !os.IsNotExist(err) {
			t.Fatalf("uncommitted new directory was kept: %v", err)
		}
	})
}

func TestConcurrentUpdates(t *testing.T) {
	repo, dir := newFixtureRepo(t, "main")
	const repository = "https://github.com/example/concurrent.git"
	cardRoot, entry, installed := installTestSkill(t, repo, dir, repository, "Alpha")
	writeFixtureFile(t, dir, "skills/alpha/file.txt", "new\n", 0o644)
	commit2 := commitFixture(t, repo, "update alpha")

	ctx := context.Background()
	requestData, err := json.Marshal(Request{
		Action: "update", Names: []string{"Alpha"}, Commit: commit2.String(),
		Expected: map[string]string{"Alpha": installed.ContentHash},
	})
	requireNoError(t, err)
	var wait sync.WaitGroup
	results := make([]Result, 2)
	errs := make([]error, 2)
	for index := 0; index < 2; index++ {
		wait.Add(1)
		go func(index int) {
			defer wait.Done()
			response, err := Execute(ctx, cardRoot, requestData)
			if err != nil {
				errs[index] = err
				return
			}
			if err := json.Unmarshal(response, &results[index]); err != nil {
				errs[index] = errors.New("invalid response JSON")
			}
		}(index)
	}
	wait.Wait()
	successes := 0
	conflicts := 0
	for index := 0; index < 2; index++ {
		if errs[index] == nil {
			successes++
			item := requireItem(t, results[index], "Alpha")
			if item.Status != StatusInstalled || item.Commit != commit2.String() {
				t.Fatalf("success item = %#v", item)
			}
			continue
		}
		code := Code(errs[index])
		if code != "EXPECTED_MISMATCH" && code != "CONFLICT" && code != "LOCK_BUSY" {
			t.Fatalf("unexpected concurrent error: %v", errs[index])
		}
		conflicts++
	}
	if successes != 1 || conflicts != 1 {
		t.Fatalf("successes=%d conflicts=%d errs=%v", successes, conflicts, errs)
	}
	state, err := readManifestForTest(cardRoot)
	requireNoError(t, err)
	if len(state.entries) != 1 || state.entries[0].Commit != commit2.String() || state.entries[0].Directory != entry.Directory {
		t.Fatalf("final manifest = %#v", state.entries)
	}
	listed, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
	requireNoError(t, err)
	if requireItem(t, listed, "Alpha").Status != StatusInstalled {
		t.Fatalf("final list = %#v", listed.Items)
	}
	if _, err := os.Stat(filepath.Join(cardRoot, ".skills-txn", "intent.json")); !os.IsNotExist(err) {
		t.Fatalf("intent left after concurrent update: %v", err)
	}
}
