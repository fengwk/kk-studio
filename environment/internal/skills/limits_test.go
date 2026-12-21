package skills

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
)

func TestSourceLimits(t *testing.T) {
	t.Run("oversized skill", func(t *testing.T) {
		repo, dir := newFixtureRepo(t, "main")
		writeFixtureSkill(t, dir, "skills/big", "Big", "Too large", nil)
		writeFixtureFile(t, dir, "skills/big/large.bin", strings.Repeat("a", maxSkillBytes+1), 0o644)
		commitFixture(t, repo, "big skill")
		const repository = "https://github.com/example/big.git"
		useTestRemote(t, repository, repo)
		_, err := executeJSON(t, context.Background(), newTestCardRoot(t), Request{Action: "discover", Repository: repository})
		requireErrorCode(t, err, "LIMIT_EXCEEDED")
	})

	t.Run("deep directory", func(t *testing.T) {
		repo, dir := newFixtureRepo(t, "main")
		writeFixtureSkill(t, dir, "skills/deep", "Deep", "Too deep", nil)
		rel := "skills/deep"
		for index := 0; index < maxSourceDepth+2; index++ {
			rel += "/d" + strconv.Itoa(index)
		}
		writeFixtureFile(t, dir, rel+"/file.txt", "x", 0o644)
		commitFixture(t, repo, "deep skill")
		const repository = "https://github.com/example/deep.git"
		useTestRemote(t, repository, repo)
		_, err := executeJSON(t, context.Background(), newTestCardRoot(t), Request{Action: "discover", Repository: repository})
		requireErrorCode(t, err, "LIMIT_EXCEEDED")
	})

	t.Run("too many selected skills", func(t *testing.T) {
		repo, dir := newFixtureRepo(t, "main")
		for index := 0; index < maxAddSkills+1; index++ {
			writeFixtureSkill(t, dir, "skills/s"+strconv.Itoa(index), "Skill "+strconv.Itoa(index), "Description", nil)
		}
		commit := commitFixture(t, repo, "many skills")
		const repository = "https://github.com/example/many.git"
		useTestRemote(t, repository, repo)
		cardRoot := newTestCardRoot(t)
		_, err := executeJSON(t, context.Background(), cardRoot, Request{
			Action: "add", Repository: repository, Ref: "refs/heads/main", Commit: commit.String(), Patterns: []string{"*"},
		})
		requireErrorCode(t, err, "LIMIT_EXCEEDED")
		state, err := readManifestForTest(cardRoot)
		requireNoError(t, err)
		if len(state.entries) != 0 {
			t.Fatalf("limit failure wrote manifest: %#v", state.entries)
		}
	})

	t.Run("active skill limit includes local directories", func(t *testing.T) {
		repo, dir := newFixtureRepo(t, "main")
		writeFixtureSkill(t, dir, "skills/one", "Incoming One", "First incoming", nil)
		writeFixtureSkill(t, dir, "skills/two", "Incoming Two", "Second incoming", nil)
		commit := commitFixture(t, repo, "incoming skills")
		const repository = "https://github.com/example/incoming.git"
		useTestRemote(t, repository, repo)
		cardRoot := newTestCardRoot(t)
		for index := 0; index < maxSkills-1; index++ {
			writeFixtureSkill(t, cardRoot, "skills/local-"+strconv.Itoa(index),
				"Local "+strconv.Itoa(index), "Local skill", nil)
		}
		_, err := executeJSON(t, context.Background(), cardRoot, Request{
			Action: "add", Repository: repository, Ref: "refs/heads/main", Commit: commit.String(),
			Names: []string{"Incoming One", "Incoming Two"},
		})
		requireErrorCode(t, err, "LIMIT_EXCEEDED")
		state, err := readManifestForTest(cardRoot)
		requireNoError(t, err)
		if state.exists || len(state.entries) != 0 {
			t.Fatalf("limit failure wrote manifest: %#v", state.entries)
		}
		added, err := executeJSON(t, context.Background(), cardRoot, Request{
			Action: "add", Repository: repository, Ref: "refs/heads/main", Commit: commit.String(),
			Names: []string{"Incoming One"},
		})
		requireNoError(t, err)
		if len(added.Items) != 1 || added.Items[0].Status != StatusInstalled {
			t.Fatalf("add at exact limit = %#v", added.Items)
		}
		state, err = readManifestForTest(cardRoot)
		requireNoError(t, err)
		if len(state.entries) != 1 {
			t.Fatalf("manifest after exact limit add = %#v", state.entries)
		}
	})
}

func TestSkillDigest(t *testing.T) {
	dirA := t.TempDir()
	dirB := t.TempDir()
	for _, dir := range []string{dirA, dirB} {
		writeFixtureFile(t, dir, "SKILL.md", "skill\n", 0o600)
		writeFixtureFile(t, dir, "sub/a.txt", "a\n", 0o600)
		writeFixtureFile(t, dir, "sub/b.txt", "b\n", 0o600)
	}
	hashA, sizeA, err := hashDirectoryPath(dirA)
	requireNoError(t, err)
	hashB, sizeB, err := hashDirectoryPath(dirB)
	requireNoError(t, err)
	if hashA != hashB || sizeA != sizeB || !validContentHash(hashA) {
		t.Fatalf("hashes differ: %s %d vs %s %d", hashA, sizeA, hashB, sizeB)
	}
	// Temp and Git metadata files are excluded from the digest.
	writeFixtureFile(t, dirA, ".DS_Store", "junk", 0o600)
	writeFixtureFile(t, dirA, "Thumbs.db", "junk", 0o600)
	writeFixtureFile(t, dirA, ".git/config", "junk", 0o600)
	hashC, _, err := hashDirectoryPath(dirA)
	requireNoError(t, err)
	if hashC != hashA {
		t.Fatalf("ignored files changed digest: %s vs %s", hashC, hashA)
	}
	writeFixtureFile(t, dirA, "sub/a.txt", "changed\n", 0o600)
	hashD, _, err := hashDirectoryPath(dirA)
	requireNoError(t, err)
	if hashD == hashA {
		t.Fatal("content change did not change digest")
	}
	if runtime.GOOS != "windows" {
		// Executable bit is part of the digest where the platform supports it.
		requireNoError(t, os.Chmod(filepath.Join(dirB, "sub", "b.txt"), 0o700))
		hashE, _, err := hashDirectoryPath(dirB)
		requireNoError(t, err)
		if hashE == hashB {
			t.Fatal("executable bit change did not change digest")
		}
	} else {
		requireNoError(t, os.Chmod(filepath.Join(dirB, "sub", "b.txt"), 0o700))
		hashE, _, err := hashDirectoryPath(dirB)
		requireNoError(t, err)
		if hashE != hashB {
			t.Fatal("unsupported executable bit changed Windows digest")
		}
	}
}
