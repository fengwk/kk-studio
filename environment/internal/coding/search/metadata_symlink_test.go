package search

import (
	"os"
	"path/filepath"
	"testing"
)

func makeSearchTestGitDir(t *testing.T, dir string) {
	t.Helper()
	for _, sub := range []string{"objects", "refs", "info"} {
		if err := os.MkdirAll(filepath.Join(dir, sub), 0o700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(dir, "HEAD"), []byte("ref: refs/heads/main\n"), 0o600); err != nil {
		t.Fatal(err)
	}
}

func symlinkOrSkip(t *testing.T, oldname, newname string) {
	t.Helper()
	if err := os.Symlink(oldname, newname); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
}

func TestExcludeSymlinkFollowedAndGitignoreSymlinkIgnored(t *testing.T) {
	root := t.TempDir()
	makeSearchTestGitDir(t, filepath.Join(root, ".git"))
	external := t.TempDir()
	excludeTarget := filepath.Join(external, "exclude")
	if err := os.WriteFile(excludeTarget, []byte("from-exclude.txt\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	symlinkOrSkip(t, excludeTarget, filepath.Join(root, ".git", "info", "exclude"))

	ignoreTarget := filepath.Join(external, "gitignore")
	if err := os.WriteFile(ignoreTarget, []byte("from-gitignore.txt\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	symlinkOrSkip(t, ignoreTarget, filepath.Join(root, ".gitignore"))

	for _, name := range []string{"from-exclude.txt", "from-gitignore.txt", "kept.txt"} {
		if err := os.WriteFile(filepath.Join(root, name), []byte("needle\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	found, err := FindContext(t.Context(), root, "*", 10)
	if err != nil {
		t.Fatal(err)
	}
	wantFound := []string{"from-gitignore.txt", "kept.txt"}
	if len(found.Results) != len(wantFound) || found.Results[0] != wantFound[0] || found.Results[1] != wantFound[1] {
		t.Fatalf("find results=%q want %q", found.Results, wantFound)
	}
	grep, err := GrepContextWithReadLease(t.Context(), root, "needle", true, false, "*", 10, unmanagedReadLease)
	if err != nil || len(grep.Results) != 2 {
		t.Fatalf("grep results=%q err=%v", grep.Results, err)
	}
}

func TestGitPointerAndCommonDirSymlinksFollowedLikeGit(t *testing.T) {
	external := t.TempDir()
	common := filepath.Join(external, "common.git")
	gitDir := filepath.Join(external, "worktree.git")
	makeSearchTestGitDir(t, common)
	makeSearchTestGitDir(t, gitDir)
	if err := os.MkdirAll(filepath.Join(common, "info"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(common, "info", "exclude"), []byte("common-ignored.txt\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	// commondir symlink points to a file naming commonDir.
	commondirTarget := filepath.Join(external, "commondir.txt")
	if err := os.WriteFile(commondirTarget, []byte(common+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	symlinkOrSkip(t, commondirTarget, filepath.Join(gitDir, "commondir"))

	// .git gitfile symlink points to a gitdir: pointer file.
	pointerTarget := filepath.Join(external, "git-pointer")
	if err := os.WriteFile(pointerTarget, []byte("gitdir: "+gitDir+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	root := t.TempDir()
	symlinkOrSkip(t, pointerTarget, filepath.Join(root, ".git"))
	if err := os.WriteFile(filepath.Join(root, "common-ignored.txt"), []byte("x\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "keep.txt"), []byte("x\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	found, err := FindContext(t.Context(), root, "*.txt", 10)
	if err != nil || len(found.Results) != 1 || found.Results[0] != "keep.txt" {
		t.Fatalf("pointer/commondir symlink rules not applied: %+v err=%v", found, err)
	}
}
