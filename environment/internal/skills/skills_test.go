package skills

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
	git "github.com/go-git/go-git/v5"
	"github.com/go-git/go-git/v5/plumbing"
)

func TestDiscoverAddListCheckUpdateRemove(t *testing.T) {
	repo, dir := newFixtureRepo(t, "main")
	writeFixtureSkill(t, dir, "skills/git-helper", "Git Helper", "Help with git", map[string]string{
		"references/guide.md": "guide\n",
	})
	writeFixtureFile(t, dir, "skills/git-helper/scripts/run.sh", "#!/bin/sh\necho hi\n", 0o755)
	writeFixtureSkill(t, dir, "review", "review", "Review code", map[string]string{"notes.txt": "notes\n"})
	writeFixtureFile(t, dir, "README.md", "repo\n", 0o644)
	commit1 := commitFixture(t, repo, "initial")

	const repository = "https://github.com/example/skills.git"
	useTestRemote(t, repository, repo)
	cardRoot := newTestCardRoot(t)
	ctx := context.Background()

	// Preview resolves the default branch and returns pinned candidates without writing active state.
	discovered, err := executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: "example/skills"})
	requireNoError(t, err)
	if len(discovered.Items) != 2 {
		t.Fatalf("discover items = %#v", discovered.Items)
	}
	if discovered.Items[0].Path != "review" || discovered.Items[1].Path != "skills/git-helper" {
		t.Fatalf("discover paths = %q, %q", discovered.Items[0].Path, discovered.Items[1].Path)
	}
	gitHelper := requireItem(t, discovered, "Git Helper")
	if gitHelper.Description != "Help with git" || gitHelper.Repository != repository ||
		gitHelper.Ref != "refs/heads/main" || gitHelper.Commit != commit1.String() ||
		gitHelper.Path != "skills/git-helper" || gitHelper.Status != StatusAvailable {
		t.Fatalf("discovered item = %#v", gitHelper)
	}
	if _, err := os.Stat(filepath.Join(cardRoot, "skills")); !os.IsNotExist(err) {
		t.Fatalf("preview must not create skills directory: %v", err)
	}
	if _, err := os.Stat(filepath.Join(cardRoot, "skills.json")); !os.IsNotExist(err) {
		t.Fatalf("preview must not create manifest: %v", err)
	}
	workEntries, err := os.ReadDir(filepath.Join(cardRoot, ".work", "skills"))
	requireNoError(t, err)
	if len(workEntries) != 0 {
		t.Fatalf("preview left staging entries: %v", workEntries)
	}

	filtered, err := executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: "example/skills", Ref: "main", Names: []string{"Git Helper"}})
	requireNoError(t, err)
	if len(filtered.Items) != 1 || filtered.Items[0].Name != "Git Helper" {
		t.Fatalf("name-filtered discover = %#v", filtered.Items)
	}
	patterned, err := executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: "example/skills", Patterns: []string{"rev*"}})
	requireNoError(t, err)
	if len(patterned.Items) != 1 || patterned.Items[0].Name != "review" {
		t.Fatalf("pattern discover = %#v", patterned.Items)
	}
	_, err = executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: "example/skills", Names: []string{"Missing"}})
	requireErrorCode(t, err, "SKILL_NOT_FOUND")

	added, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "add", Repository: "example/skills", Ref: "refs/heads/main",
		Commit: commit1.String(), Names: []string{"Git Helper"},
	})
	requireNoError(t, err)
	if len(added.Items) != 1 {
		t.Fatalf("add result = %#v", added.Items)
	}
	installed := added.Items[0]
	if installed.Status != StatusInstalled || installed.Commit != commit1.String() ||
		installed.ContentHash == "" || installed.Path != "skills/git-helper" {
		t.Fatalf("installed item = %#v", installed)
	}
	manifestState, err := readManifestForTest(cardRoot)
	requireNoError(t, err)
	if len(manifestState.entries) != 1 || manifestState.entries[0].Name != "Git Helper" {
		t.Fatalf("manifest = %#v", manifestState.entries)
	}
	directory := manifestState.entries[0].Directory
	installedPath := filepath.Join(cardRoot, "skills", directory)
	if _, err := os.Stat(filepath.Join(installedPath, "SKILL.md")); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(installedPath, "references", "guide.md")); err != nil {
		t.Fatal(err)
	}
	hash, _, err := hashDirectoryPath(installedPath)
	requireNoError(t, err)
	if hash != installed.ContentHash {
		t.Fatalf("installed hash = %s, manifest = %s", hash, installed.ContentHash)
	}
	if runtime.GOOS != "windows" {
		info, err := os.Stat(filepath.Join(installedPath, "scripts", "run.sh"))
		requireNoError(t, err)
		if info.Mode().Perm()&0o111 == 0 {
			t.Fatalf("executable bit was not preserved: %v", info.Mode())
		}
	}
	workEntries, err = os.ReadDir(filepath.Join(cardRoot, ".work", "skills"))
	requireNoError(t, err)
	if len(workEntries) != 0 {
		t.Fatalf("add left staging entries: %v", workEntries)
	}

	// A name conflict is never overwritten.
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "add", Repository: "example/skills", Ref: "refs/heads/main",
		Commit: commit1.String(), Names: []string{"Git Helper"},
	})
	requireErrorCode(t, err, "SKILL_EXISTS")

	// A manual local skill is discoverable and untouched by managed operations.
	writeFixtureSkill(t, cardRoot, "skills/manual", "Manual Skill", "Placed by hand", map[string]string{"local.txt": "local\n"})
	listed, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"})
	requireNoError(t, err)
	if len(listed.Items) != 2 {
		t.Fatalf("list items = %#v", listed.Items)
	}
	manual := requireItem(t, listed, "Manual Skill")
	if manual.Status != StatusLocal || manual.Description != "Placed by hand" {
		t.Fatalf("manual item = %#v", manual)
	}
	if requireItem(t, listed, "Git Helper").Status != StatusInstalled {
		t.Fatalf("managed item = %#v", listed)
	}
	rawList, err := Execute(ctx, cardRoot, []byte(`{"action":"list"}`))
	requireNoError(t, err)
	if strings.Contains(string(rawList), cardRoot) {
		t.Fatalf("list result exposed host path: %s", rawList)
	}

	// Local modification is reported and never overwritten or removed silently.
	extraPath := filepath.Join(installedPath, "extra.txt")
	writeFixtureFile(t, cardRoot, filepath.ToSlash(filepath.Join("skills", directory, "extra.txt")), "manual edit\n", 0o644)
	listed, err = executeJSON(t, ctx, cardRoot, Request{Action: "list"})
	requireNoError(t, err)
	if requireItem(t, listed, "Git Helper").Status != StatusModified {
		t.Fatalf("modified status = %#v", requireItem(t, listed, "Git Helper"))
	}
	checked, err := executeJSON(t, ctx, cardRoot, Request{Action: "check", Names: []string{"Git Helper"}})
	requireNoError(t, err)
	if requireItem(t, checked, "Git Helper").Status != StatusModified {
		t.Fatalf("check modified = %#v", checked.Items)
	}
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "update", Names: []string{"Git Helper"}, Commit: commit1.String(),
		Expected: map[string]string{"Git Helper": installed.ContentHash},
	})
	requireErrorCode(t, err, "SKILL_MODIFIED")
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "remove", Names: []string{"Git Helper"},
		Expected: map[string]string{"Git Helper": installed.ContentHash},
	})
	requireErrorCode(t, err, "SKILL_MODIFIED")
	requireNoError(t, os.Remove(extraPath))

	// A moved branch with changed content reports an update and rejects stale confirmations.
	writeFixtureFile(t, dir, "skills/git-helper/notes.md", "new notes\n", 0o644)
	writeFixtureSkill(t, dir, "upstream-new", "Upstream New", "Not selected", nil)
	commit2 := commitFixture(t, repo, "update git helper")
	checked, err = executeJSON(t, ctx, cardRoot, Request{Action: "check"})
	requireNoError(t, err)
	checkItem := requireItem(t, checked, "Git Helper")
	if checkItem.Status != StatusUpdate || checkItem.Commit != commit1.String() ||
		checkItem.TargetCommit != commit2.String() || checkItem.ContentHash != installed.ContentHash {
		t.Fatalf("check update = %#v", checkItem)
	}
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "update", Names: []string{"Git Helper"}, Commit: commit1.String(),
		Expected: map[string]string{"Git Helper": installed.ContentHash},
	})
	requireErrorCode(t, err, "SOURCE_CHANGED")
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "update", Names: []string{"Git Helper"}, Commit: commit2.String(),
		Expected: map[string]string{"Git Helper": "sha256:" + strings.Repeat("0", 64)},
	})
	requireErrorCode(t, err, "EXPECTED_MISMATCH")
	updated, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "update", Names: []string{"Git Helper"}, Commit: commit2.String(),
		Expected: map[string]string{"Git Helper": installed.ContentHash},
	})
	requireNoError(t, err)
	updatedItem := requireItem(t, updated, "Git Helper")
	if updatedItem.Status != StatusInstalled || updatedItem.Commit != commit2.String() ||
		updatedItem.ContentHash == installed.ContentHash {
		t.Fatalf("updated item = %#v", updatedItem)
	}
	if _, err := os.Stat(filepath.Join(installedPath, "notes.md")); err != nil {
		t.Fatalf("updated file missing: %v", err)
	}
	listed, err = executeJSON(t, ctx, cardRoot, Request{Action: "list"})
	requireNoError(t, err)
	if _, ok := itemByName(listed.Items, "Upstream New"); ok {
		t.Fatalf("update must not add upstream new skills: %#v", listed.Items)
	}
	checked, err = executeJSON(t, ctx, cardRoot, Request{Action: "check"})
	requireNoError(t, err)
	if requireItem(t, checked, "Git Helper").Status != StatusCurrent {
		t.Fatalf("check current = %#v", checked.Items)
	}
	noop, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "update", Names: []string{"Git Helper"}, Commit: commit2.String(),
		Expected: map[string]string{"Git Helper": updatedItem.ContentHash},
	})
	requireNoError(t, err)
	if requireItem(t, noop, "Git Helper").Status != StatusCurrent {
		t.Fatalf("update no-op = %#v", noop.Items)
	}

	// A new commit with identical skill content fast-forwards metadata without rewriting files.
	writeFixtureFile(t, dir, "README.md", "repo changed\n", 0o644)
	commit3 := commitFixture(t, repo, "unrelated change")
	beforeInfo, err := os.Stat(filepath.Join(installedPath, "SKILL.md"))
	requireNoError(t, err)
	checked, err = executeJSON(t, ctx, cardRoot, Request{Action: "check"})
	requireNoError(t, err)
	checkItem = requireItem(t, checked, "Git Helper")
	if checkItem.Status != StatusUpdate || checkItem.TargetCommit != commit3.String() || checkItem.ContentHash != updatedItem.ContentHash {
		t.Fatalf("check same content = %#v", checkItem)
	}
	fastForward, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "update", Names: []string{"Git Helper"}, Commit: commit3.String(),
		Expected: map[string]string{"Git Helper": updatedItem.ContentHash},
	})
	requireNoError(t, err)
	if requireItem(t, fastForward, "Git Helper").Commit != commit3.String() {
		t.Fatalf("fast-forward = %#v", fastForward.Items)
	}
	afterInfo, err := os.Stat(filepath.Join(installedPath, "SKILL.md"))
	requireNoError(t, err)
	if !beforeInfo.ModTime().Equal(afterInfo.ModTime()) {
		t.Fatalf("skill files were rewritten for unchanged content")
	}
	manifestState, err = readManifestForTest(cardRoot)
	requireNoError(t, err)
	if manifestState.entries[0].Commit != commit3.String() {
		t.Fatalf("manifest commit not fast-forwarded: %#v", manifestState.entries)
	}

	// Remove requires the expected hash and leaves manual skills untouched.
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "remove", Names: []string{"Git Helper"},
		Expected: map[string]string{"Git Helper": installed.ContentHash},
	})
	requireErrorCode(t, err, "EXPECTED_MISMATCH")
	removed, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "remove", Names: []string{"Git Helper"},
		Expected: map[string]string{"Git Helper": updatedItem.ContentHash},
	})
	requireNoError(t, err)
	if requireItem(t, removed, "Git Helper").Status != StatusRemoved {
		t.Fatalf("remove result = %#v", removed.Items)
	}
	if _, err := os.Stat(installedPath); !os.IsNotExist(err) {
		t.Fatalf("removed skill directory still exists: %v", err)
	}
	listed, err = executeJSON(t, ctx, cardRoot, Request{Action: "list"})
	requireNoError(t, err)
	if len(listed.Items) != 1 || listed.Items[0].Name != "Manual Skill" || listed.Items[0].Status != StatusLocal {
		t.Fatalf("list after remove = %#v", listed.Items)
	}
	if _, err := os.Stat(filepath.Join(cardRoot, "skills", "manual", "local.txt")); err != nil {
		t.Fatalf("manual skill was touched: %v", err)
	}
}

func itemByName(items []Item, name string) (Item, bool) {
	for _, item := range items {
		if item.Name == name {
			return item, true
		}
	}
	return Item{}, false
}

func readManifestForTest(cardRoot string) (*manifestState, error) {
	card, err := openCard(cardRoot)
	if err != nil {
		return nil, err
	}
	defer card.close()
	return readManifest(card)
}

func TestDiscoverAndAddPatternsRootSkillAndTagPeeling(t *testing.T) {
	repo, dir := newFixtureRepo(t, "main")
	writeFixtureFile(t, dir, "SKILL.md", "---\nname: Root Skill\ndescription: Root level\n---\n", 0o644)
	writeFixtureFile(t, dir, "resource.txt", "root resource\n", 0o644)
	commit1 := commitFixture(t, repo, "root skill")
	if _, err := repo.CreateTag("v1", commit1, &git.CreateTagOptions{
		Tagger: fixtureSignature(), Message: "v1",
	}); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(dir, "SKILL.md")); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(dir, "resource.txt")); err != nil {
		t.Fatal(err)
	}
	writeFixtureSkill(t, dir, "skills/alpha", "Alpha", "First", nil)
	writeFixtureSkill(t, dir, "skills/beta", "Beta", "Second", nil)
	commit2 := commitFixture(t, repo, "subdir skills")
	if _, err := repo.CreateTag("v2", commit2, nil); err != nil {
		t.Fatal(err)
	}

	const repository = "https://github.com/example/tags.git"
	useTestRemote(t, repository, repo)
	cardRoot := newTestCardRoot(t)
	ctx := context.Background()

	rootPreview, err := executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: repository, Ref: "v1"})
	requireNoError(t, err)
	if len(rootPreview.Items) != 1 {
		t.Fatalf("root skill preview = %#v", rootPreview.Items)
	}
	rootItem := rootPreview.Items[0]
	if rootItem.Name != "Root Skill" || rootItem.Path != "." || rootItem.Ref != "refs/tags/v1" || rootItem.Commit != commit1.String() {
		t.Fatalf("root skill = %#v", rootItem)
	}
	addedRoot, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "add", Repository: repository, Ref: "refs/tags/v1", Commit: commit1.String(), Names: []string{"Root Skill"},
	})
	requireNoError(t, err)
	if requireItem(t, addedRoot, "Root Skill").Status != StatusInstalled {
		t.Fatalf("root add = %#v", addedRoot.Items)
	}

	tagPreview, err := executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: repository, Ref: "v2"})
	requireNoError(t, err)
	if len(tagPreview.Items) != 2 || tagPreview.Items[0].Name != "Alpha" || tagPreview.Items[1].Name != "Beta" {
		t.Fatalf("lightweight tag preview = %#v", tagPreview.Items)
	}
	if tagPreview.Items[0].Commit != commit2.String() || tagPreview.Items[0].Ref != "refs/tags/v2" {
		t.Fatalf("lightweight tag item = %#v", tagPreview.Items[0])
	}
	addedPattern, err := executeJSON(t, ctx, cardRoot, Request{
		Action: "add", Repository: repository, Ref: "refs/tags/v2", Commit: commit2.String(), Patterns: []string{"*"},
	})
	requireNoError(t, err)
	if len(addedPattern.Items) != 2 {
		t.Fatalf("pattern add = %#v", addedPattern.Items)
	}

	// Moving a tag must not silently install the old confirmed commit.
	if err := repo.Storer.RemoveReference(plumbing.NewTagReferenceName("v2")); err != nil {
		t.Fatal(err)
	}
	if _, err := repo.CreateTag("v2", commit1, nil); err != nil {
		t.Fatal(err)
	}
	_, err = executeJSON(t, ctx, cardRoot, Request{
		Action: "add", Repository: repository, Ref: "refs/tags/v2", Commit: commit2.String(), Patterns: []string{"*"},
	})
	requireErrorCode(t, err, "SOURCE_CHANGED")

	// A tag and branch with the same short name is ambiguous.
	if _, err := repo.CreateTag("main", commit1, nil); err != nil {
		t.Fatal(err)
	}
	_, err = executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: repository, Ref: "main"})
	requireErrorCode(t, err, "REF_INVALID")
	_, err = executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: repository, Ref: "missing-branch"})
	requireErrorCode(t, err, "REF_NOT_FOUND")
	_, err = executeJSON(t, ctx, cardRoot, Request{Action: "discover", Repository: repository, Ref: "refs/heads/missing"})
	requireErrorCode(t, err, "REF_NOT_FOUND")
}

func TestRepositoryAndRefValidation(t *testing.T) {
	valid := map[string]string{
		"example/skills":                         "https://github.com/example/skills.git",
		"example/skills.git":                     "https://github.com/example/skills.git",
		"https://github.com/example/skills":      "https://github.com/example/skills.git",
		"https://github.com/example/skills.git":  "https://github.com/example/skills.git",
		"https://github.com/example/skills/":     "https://github.com/example/skills.git",
		"https://git.example.com/team/repo":      "https://git.example.com/team/repo",
		"https://git.example.com/team/repo.git":  "https://git.example.com/team/repo.git",
		"https://git.example.com:8443/team/repo": "https://git.example.com:8443/team/repo",
	}
	for input, want := range valid {
		got, err := normalizeRepository(input)
		requireNoError(t, err)
		if got != want {
			t.Fatalf("normalizeRepository(%q) = %q, want %q", input, got, want)
		}
	}
	invalid := []string{
		"", "http://github.com/example/skills", "ssh://git@github.com/example/skills",
		"git://github.com/example/skills", "file:///tmp/repo", "/tmp/repo",
		"https://user:pass@github.com/example/skills", "https://github.com/example/skills?token=x",
		"https://github.com/example/skills#frag", "https://github.com", "https://github.com/",
		"https://github.com/a/../b", "https://github.com/a/%2e%2e/b", "https://github.com/a\\b/c",
		"https://github.com/example/skills with space", "github.com/example/skills",
		"example/skills/extra",
	}
	for _, input := range invalid {
		if _, err := normalizeRepository(input); err == nil || Code(err) != "REPOSITORY_INVALID" {
			t.Fatalf("normalizeRepository(%q) error = %v, want REPOSITORY_INVALID", input, err)
		}
	}

	for _, ref := range []string{"refs/heads/main", "refs/tags/v1.2.3", "feature/one"} {
		if err := validateRefInput(ref); err != nil {
			t.Fatalf("validateRefInput(%q) error = %v", ref, err)
		}
	}
	for _, ref := range []string{"refs/heads/../main", "refs/heads/main:other", "refs/heads/a b", "refs/heads/a.lock", "refs/heads/.hidden", "refs/remotes/origin/main", strings.Repeat("a", 40)} {
		if err := validateRefInput(ref); err == nil || Code(err) != "REF_INVALID" {
			t.Fatalf("validateRefInput(%q) error = %v, want REF_INVALID", ref, err)
		}
	}
}

func TestPublicAddressPolicy(t *testing.T) {
	public := []string{"140.82.112.3", "8.8.8.8", "2606:4700:4700::1111"}
	for _, raw := range public {
		addr := netip.MustParseAddr(raw)
		if !isPublicAddr(addr) {
			t.Fatalf("expected public address: %s", raw)
		}
	}
	private := []string{
		"127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254",
		"100.100.100.200", "0.0.0.0", "224.0.0.1", "255.255.255.255",
		"::1", "fc00::1", "fe80::1", "::ffff:127.0.0.1", "2001:db8::1", "ff02::1",
	}
	for _, raw := range private {
		addr := netip.MustParseAddr(raw)
		if isPublicAddr(addr) {
			t.Fatalf("expected non-public address: %s", raw)
		}
	}

	original := lookupHost
	defer func() { lookupHost = original }()
	lookupHost = func(context.Context, string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil
	}
	err := validatePublicHost(context.Background(), "example.com")
	requireErrorCode(t, err, "REPOSITORY_INVALID")

	lookupHost = func(context.Context, string) ([]netip.Addr, error) {
		return nil, errors.New("dns failed")
	}
	err = validatePublicHost(context.Background(), "example.com")
	requireErrorCode(t, err, "SOURCE_UNAVAILABLE")
}

func TestDownloadBudget(t *testing.T) {
	budget := &fetchBudget{used: maxSourceDownload}
	body := &budgetReadCloser{body: io.NopCloser(strings.NewReader("x")), budget: budget}
	if _, err := body.Read(make([]byte, 1)); !errors.Is(err, errDownloadLimit) {
		t.Fatalf("read error = %v, want download limit", err)
	}
	if !budget.over() {
		t.Fatal("budget did not record overflow")
	}
}

func TestRequestValidation(t *testing.T) {
	cardRoot := newTestCardRoot(t)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := Execute(ctx, cardRoot, []byte(`{"action":"list"}`)); err == nil || Code(err) != "CANCELED" {
		t.Fatalf("canceled list error = %v", err)
	}
	if _, err := Execute(ctx, cardRoot, []byte(`{"action":"discover","repository":"example/skills"}`)); err == nil || Code(err) != "CANCELED" {
		t.Fatalf("canceled discover error = %v", err)
	}
	cases := []struct {
		body string
		code string
	}{
		{`{}`, "INVALID_REQUEST"},
		{`{"action":"unknown"}`, "INVALID_REQUEST"},
		{`{"action":"list","repository":"example/skills"}`, "INVALID_REQUEST"},
		{`{"action":"discover"}`, "INVALID_REQUEST"},
		{`{"action":"add","repository":"example/skills","commit":"bad","names":["A"]}`, "INVALID_REQUEST"},
		{`{"action":"add","repository":"example/skills","commit":"` + strings.Repeat("a", 40) + `"}`, "INVALID_REQUEST"},
		{`{"action":"update","names":["A"],"expected":{"A":"sha256:` + strings.Repeat("a", 64) + `"}}`, "INVALID_REQUEST"},
		{`{"action":"remove","names":["A"],"expected":{}}`, "INVALID_REQUEST"},
		{`{"action":"list","unexpected":true}`, "INVALID_REQUEST"},
		{`{"action":"list"} trailing`, "INVALID_REQUEST"},
	}
	for _, tc := range cases {
		_, err := Execute(context.Background(), cardRoot, []byte(tc.body))
		if err == nil || Code(err) != tc.code {
			t.Fatalf("Execute(%s) error = %v (code %q), want %s", tc.body, err, Code(err), tc.code)
		}
	}
	if _, err := Execute(context.Background(), cardRoot, []byte("{\"action\":\"list\"}\xff")); err == nil || Code(err) != "INVALID_REQUEST" {
		t.Fatalf("invalid UTF-8 request error = %v", err)
	}
	names := make([]string, maxSkills+1)
	for index := range names {
		names[index] = "Skill " + strings.Repeat("x", index%3) + string(rune('A'+index%26)) + "-" + strconv.Itoa(index)
	}
	patterns := make([]string, maxSkills+1)
	for index := range patterns {
		patterns[index] = "pattern-" + strconv.Itoa(index)
	}
	expected := make(map[string]string, maxSkills+1)
	for index := 0; index <= maxSkills; index++ {
		name := "Expected " + strconv.Itoa(index)
		expected[name] = "sha256:" + strings.Repeat("a", 64)
	}
	oversized := []Request{
		{Action: "check", Names: names},
		{Action: "discover", Repository: "example/skills", Patterns: patterns},
		{Action: "discover", Repository: "example/skills", Names: names[:64], Patterns: patterns[:65]},
		{Action: "remove", Names: []string{"A"}, Expected: expected},
	}
	for _, request := range oversized {
		data, marshalErr := json.Marshal(request)
		requireNoError(t, marshalErr)
		_, err := Execute(context.Background(), cardRoot, data)
		if err == nil || Code(err) != "INVALID_REQUEST" {
			t.Fatalf("oversized request %s error = %v", data, err)
		}
	}
	// A missing card root is a domain error rather than an empty card.
	_, err := Execute(context.Background(), filepath.Join(t.TempDir(), uuid.New()), []byte(`{"action":"list"}`))
	requireErrorCode(t, err, "CARD_NOT_FOUND")
}

func TestMalformedSourceSkills(t *testing.T) {
	repo, dir := newFixtureRepo(t, "main")
	writeFixtureFile(t, dir, "skills/broken/SKILL.md", "---\nname: Broken\n---\n", 0o644)
	commitFixture(t, repo, "broken")
	const repository = "https://github.com/example/broken.git"
	useTestRemote(t, repository, repo)
	cardRoot := newTestCardRoot(t)
	_, err := executeJSON(t, context.Background(), cardRoot, Request{Action: "discover", Repository: repository})
	requireErrorCode(t, err, "INVALID_SKILL")

	repo2, dir2 := newFixtureRepo(t, "main")
	writeFixtureSkill(t, dir2, "skills/one", "Same", "First", nil)
	writeFixtureSkill(t, dir2, "skills/two", "Same", "Second", nil)
	commitFixture(t, repo2, "duplicate")
	const repository2 = "https://github.com/example/duplicate.git"
	useTestRemote(t, repository2, repo2)
	_, err = executeJSON(t, context.Background(), cardRoot, Request{Action: "discover", Repository: repository2})
	requireErrorCode(t, err, "DUPLICATE_SKILL_NAME")

	repo3, dir3 := newFixtureRepo(t, "main")
	writeFixtureSkill(t, dir3, "skills/one", "Safe", "Safe", nil)
	if err := os.Symlink("SKILL.md", filepath.Join(dir3, "skills", "one", "link")); err != nil {
		t.Fatal(err)
	}
	commitFixture(t, repo3, "unsafe symlink")
	const repository3 = "https://github.com/example/unsafe.git"
	useTestRemote(t, repository3, repo3)
	_, err = executeJSON(t, context.Background(), cardRoot, Request{Action: "discover", Repository: repository3})
	requireErrorCode(t, err, "UNSAFE_ENTRY")
	if err := validateComponent("CON"); err == nil {
		t.Fatal("Windows reserved name was accepted")
	}
	if err := validateSourcePath("skills/../escape"); err == nil {
		t.Fatal("path traversal was accepted")
	}
}
