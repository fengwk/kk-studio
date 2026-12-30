package coding

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"github.com/fengwk/kk-studio/environment/internal/workspace"
)

const (
	wsSessionID = "9007199254740993"
	wsThreadA   = "9007199254740994"
	wsThreadB   = "9007199254740995"
	wsOpOne     = "44444444-4444-4444-8444-444444444444"
	wsOpTwo     = "55555555-5555-4555-8555-555555555555"
)

// shortTempDir keeps managed Git paths below the Windows limit; t.TempDir embeds the test name.
func shortTempDir(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("", "ws")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	return dir
}

func wsCall(t *testing.T, p Provider, args map[string]any) runtime.CapabilityResult {
	t.Helper()
	executor := p.Capabilities()["host.workspace"]
	if executor == nil {
		t.Fatal("host.workspace capability is not registered")
	}
	wire, err := json.Marshal(args)
	if err != nil {
		t.Fatal(err)
	}
	exits := 0
	result, err := executor(context.Background(), runtime.CapabilityCall{
		InvocationID: wsOpOne, Arguments: wire, MaxOutputBytes: 4 << 20,
	}, runtime.CapabilityContext{ConfirmExecutionExit: func() { exits++ }})
	if err != nil {
		t.Fatalf("host.workspace returned Go error: %v", err)
	}
	if exits != 1 {
		t.Fatalf("ConfirmExecutionExit calls = %d, want 1", exits)
	}
	return result
}

func wsOK(t *testing.T, result runtime.CapabilityResult, target any) {
	t.Helper()
	if result.Error {
		t.Fatalf("unexpected workspace error: %s %v", result.Details, result.Contents)
	}
	if len(result.Contents) != 0 {
		t.Fatalf("host.workspace success must not emit tool contents: %v", result.Contents)
	}
	if err := json.Unmarshal(result.Details, target); err != nil {
		t.Fatalf("decode workspace details %s: %v", result.Details, err)
	}
}

func wsCode(t *testing.T, result runtime.CapabilityResult) string {
	t.Helper()
	if !result.Error {
		t.Fatalf("expected workspace failure, got %s", result.Details)
	}
	var body struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(result.Details, &body); err != nil || body.Code == "" {
		t.Fatalf("missing stable error code in %s", result.Details)
	}
	for _, forbidden := range []string{"/tmp/", "git:", "fatal:", ".kk-studio-git-control"} {
		if strings.Contains(string(result.Details), forbidden) {
			t.Fatalf("error details leaked internal detail %q: %s", forbidden, result.Details)
		}
	}
	return body.Code
}

func wsSnapshot(t *testing.T, p Provider, threadID, opID string) string {
	t.Helper()
	var view struct {
		Commit string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": threadID, "operationId": opID,
	}), &view)
	return view.Commit
}

func TestHostWorkspaceLifecycleAndMaterialOperations(t *testing.T) {
	m, err := workspace.NewManager(shortTempDir(t))
	if err != nil {
		t.Fatal(err)
	}
	p := Provider{Workspaces: m}

	var probe struct {
		Available bool `json:"available"`
	}
	wsOK(t, wsCall(t, p, map[string]any{"op": "AVAILABLE"}), &probe)
	if !probe.Available {
		t.Fatal("git must be available for workspace lifecycle test")
	}

	var checkout struct {
		Directory string `json:"directory"`
		Commit    string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "PREPARE", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &checkout)
	dirA, initialCommit := checkout.Directory, checkout.Commit
	if dirA == "" || len(initialCommit) != 40 {
		t.Fatalf("unexpected checkout: %+v", checkout)
	}

	var status workspaceStatusView
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &status)
	if status.Commit == nil || status.UnavailableReason != nil || status.Directory != dirA {
		t.Fatalf("healthy inspect mismatch: %+v", status)
	}

	// A fresh never-prepared session thread inspect reports NOT_PREPARED with null commit.
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadB,
	}), &status)
	if status.Commit != nil || status.UnavailableReason == nil || *status.UnavailableReason == "" {
		t.Fatalf("unprepared inspect mismatch: %+v", status)
	}

	if err := os.WriteFile(filepath.Join(dirA, "empty.txt"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	content := "hello workspace\n"
	if err := os.WriteFile(filepath.Join(dirA, "notes.txt"), []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	var capture struct {
		Commit string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "CAPTURE_READ_ONLY", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": wsOpOne,
	}), &capture)
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &status)
	if capture.Commit == initialCommit || len(capture.Commit) != 40 || status.Commit == nil || *status.Commit != initialCommit {
		t.Fatal("capture must include live changes without publishing them to the branch")
	}
	baseCommit := wsSnapshot(t, p, wsThreadA, wsOpOne)

	// Zero-byte material serializes with explicit empty string data and size 0.
	var readBack struct {
		Size int    `json:"size"`
		Data string `json:"data"`
	}
	emptyRead := wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": baseCommit, "filePath": "empty.txt", "maxBytes": 1024,
	})
	wsOK(t, emptyRead, &readBack)
	if readBack.Size != 0 || readBack.Data != "" || !strings.Contains(string(emptyRead.Details), `"data":""`) {
		t.Fatalf("zero-byte read mismatch: %s", emptyRead.Details)
	}

	wsOK(t, wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": baseCommit, "filePath": "notes.txt", "maxBytes": 1024,
	}), &readBack)
	decoded, err := base64.StdEncoding.DecodeString(readBack.Data)
	if err != nil || readBack.Size != len(content) || string(decoded) != content {
		t.Fatalf("read material mismatch: size=%d data=%q err=%v", readBack.Size, decoded, err)
	}

	// Snapshot operation key reuse returns the original commit after later writes.
	if err := os.WriteFile(filepath.Join(dirA, "notes.txt"), []byte("later write\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := wsSnapshot(t, p, wsThreadA, wsOpOne); got != baseCommit {
		t.Fatalf("operation key not idempotent: %s vs %s", got, baseCommit)
	}
	snap2 := wsSnapshot(t, p, wsThreadA, wsOpTwo)
	if snap2 == baseCommit {
		t.Fatal("new snapshot after later write must produce a new commit")
	}

	// Real kernel MergeBase: common base and explicit null for unrelated roots ("", nil).
	var common struct {
		Commit *string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "MERGE_BASE", "sessionId": wsSessionID, "source": initialCommit, "target": snap2,
	}), &common)
	if common.Commit == nil || *common.Commit != initialCommit {
		t.Fatalf("mergeBase = %+v, want %s", common, initialCommit)
	}

	// Prepare thread B (same bare repo), then rebuild its baseline into a parentless root commit.
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": initialCommit,
	}), &checkout)
	if err := os.WriteFile(filepath.Join(checkout.Directory, "root-b.txt"), []byte("root b\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	// Confirmed branch loss on thread B (THREAD_BRANCH_MISSING) is safe to rebuild via REBUILD.
	repoDir := filepath.Join(filepath.Dir(filepath.Dir(dirA)), "repo.git")
	branchRefName := "refs/heads/threads/" + wsThreadB
	if out, err := exec.Command("git", "--git-dir="+repoDir, "update-ref", "-d", branchRefName).CombinedOutput(); err != nil {
		t.Fatalf("delete thread B branch ref: %v %s", err, out)
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadB,
	}), &status)
	if status.UnavailableReason == nil || *status.UnavailableReason != "THREAD_BRANCH_MISSING" {
		t.Fatalf("deleted branch status = %+v, want THREAD_BRANCH_MISSING", status)
	}
	ticketB := wsArmRebuild(t, p, wsSessionID, wsThreadB)
	var rebuilt struct {
		Commit string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadB, "ticket": ticketB,
	}), &rebuilt)
	wantNoBase := wsCall(t, p, map[string]any{
		"op": "MERGE_BASE", "sessionId": wsSessionID, "source": baseCommit, "target": rebuilt.Commit,
	})
	wsOK(t, wantNoBase, &common)
	if common.Commit != nil || !strings.Contains(string(wantNoBase.Details), `"commit":null`) {
		t.Fatalf("unrelated roots mergeBase must return explicit null commit: %s", wantNoBase.Details)
	}

	var diff struct {
		Changes []workspaceChangeView `json:"changes"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "DIFF", "sessionId": wsSessionID, "from": initialCommit, "to": baseCommit,
	}), &diff)
	if len(diff.Changes) != 2 {
		t.Fatalf("unexpected diff: %+v", diff.Changes)
	}

	// Material missing at a valid commit and commit missing have distinct stable codes.
	missingMaterial := wsCode(t, wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": baseCommit, "filePath": "absent.txt", "maxBytes": 100,
	}))
	missingCommit := wsCode(t, wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("9", 40), "filePath": "notes.txt", "maxBytes": 100,
	}))
	if missingMaterial != "WORKSPACE_MATERIAL_UNAVAILABLE" || missingCommit != "WORKSPACE_COMMIT_UNAVAILABLE" {
		t.Fatalf("material=%s commit=%s codes must be distinct and stable", missingMaterial, missingCommit)
	}
	for _, args := range []map[string]any{
		{"op": "MERGE_BASE", "sessionId": wsSessionID, "source": baseCommit, "target": strings.Repeat("9", 40)},
		{"op": "DIFF", "sessionId": wsSessionID, "from": strings.Repeat("9", 40), "to": baseCommit},
		{"op": "FORK", "sessionId": wsSessionID, "threadId": "9223372036854775807", "commit": strings.Repeat("9", 40)},
	} {
		if got := wsCode(t, wsCall(t, p, args)); got != "WORKSPACE_COMMIT_UNAVAILABLE" {
			t.Fatalf("missing commit code = %s for %v", got, args["op"])
		}
	}

	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": baseCommit, "filePath": "notes.txt", "maxBytes": 3,
	})); got != "WORKSPACE_TOO_LARGE" {
		t.Fatalf("oversized read code = %s, want WORKSPACE_TOO_LARGE", got)
	}
	// REBUILD on a healthy workspace is refused with a non-success stable code and keeps branch head.
	healthyHead := wsSnapshot(t, p, wsThreadA, wsOpTwo)
	rebuildRefused := wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA,
		"ticket": wsArmRebuild(t, p, wsSessionID, wsThreadA),
	})
	if got := wsCode(t, rebuildRefused); got != "WORKSPACE_UNAVAILABLE" {
		t.Fatalf("healthy REBUILD refusal code = %s, want WORKSPACE_UNAVAILABLE", got)
	}
	if after := wsSnapshot(t, p, wsThreadA, "55555555-5555-4555-8555-555555555599"); after != healthyHead {
		t.Fatalf("healthy rebuild refusal changed state: %s -> %s", healthyHead, after)
	}

	// Corrupt bare repo metadata surfaces as REPOSITORY_CORRUPT through host.workspace.
	if err := os.RemoveAll(repoDir); err != nil {
		t.Fatal(err)
	}
	var corruptStatus workspaceStatusView
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &corruptStatus)
	if corruptStatus.UnavailableReason == nil || *corruptStatus.UnavailableReason != "REPOSITORY_CORRUPT" || corruptStatus.Commit != nil {
		t.Fatalf("deleted bare repo status = %+v, want REPOSITORY_CORRUPT with null commit", corruptStatus)
	}
}

func wsArmRebuild(t *testing.T, p Provider, sessionID, threadID string) string {
	t.Helper()
	var view struct {
		Ticket string `json:"ticket"`
	}
	res := wsCall(t, p, map[string]any{
		"op": "ARM_REBUILD", "sessionId": sessionID, "threadId": threadID,
	})
	wsOK(t, res, &view)
	if view.Ticket == "" || len(view.Ticket) != 36 || !uuid.Canonical(view.Ticket) {
		t.Fatalf("invalid ARM_REBUILD ticket: %s", res.Details)
	}
	return view.Ticket
}

func TestHostWorkspaceRebuildFenceAndTicketProtocol(t *testing.T) {
	root := shortTempDir(t)
	m, err := workspace.NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	p := Provider{Workspaces: m}
	var checkout struct {
		Directory string `json:"directory"`
		Commit    string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "PREPARE", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &checkout)
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": checkout.Commit,
	}), &checkout)

	// Old ticketless REBUILD shape and ARM with extra fields are rejected by exact-keys gate.
	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA,
	})); got != "INVALID_ARGUMENT" {
		t.Fatalf("ticketless REBUILD code = %s, want INVALID_ARGUMENT", got)
	}
	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": uuid.New(),
	})); got != "WORKSPACE_REBUILD_TICKET" {
		t.Fatalf("never-armed canonical ticket code = %s, want WORKSPACE_REBUILD_TICKET", got)
	}

	ticketA := wsArmRebuild(t, p, wsSessionID, wsThreadA)
	ticketB := wsArmRebuild(t, p, wsSessionID, wsThreadB)
	// A newer ARM on thread A replaces ticketA without touching thread B's ticket.
	replacedA := wsArmRebuild(t, p, wsSessionID, wsThreadA)
	if replacedA == ticketA {
		t.Fatal("ARM did not rotate ticket")
	}
	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": ticketA,
	})); got != "WORKSPACE_REBUILD_TICKET" {
		t.Fatalf("replaced ticket code = %s, want WORKSPACE_REBUILD_TICKET", got)
	}

	// FENCE on A revokes replacedA only, returns exact {} and leaves B armed.
	fenceRes := wsCall(t, p, map[string]any{
		"op": "FENCE_REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA,
	})
	wsOK(t, fenceRes, &map[string]any{})
	if strings.TrimSpace(string(fenceRes.Details)) != "{}" {
		t.Fatalf("FENCE_REBUILD details = %s, want {}", fenceRes.Details)
	}
	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": replacedA,
	})); got != "WORKSPACE_REBUILD_TICKET" {
		t.Fatalf("fenced ticket code = %s, want WORKSPACE_REBUILD_TICKET", got)
	}
	// Sibling B ticket passes ticket gate (fails healthy-state gate with WORKSPACE_UNAVAILABLE).
	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadB, "ticket": ticketB,
	})); got != "WORKSPACE_UNAVAILABLE" {
		t.Fatalf("sibling ticket after FENCE on A = %s, want WORKSPACE_UNAVAILABLE (state refusal)", got)
	}

	// Manager restart (new instance on same root) drops all in-memory tickets.
	oldTicket := wsArmRebuild(t, p, wsSessionID, wsThreadA)
	restarted, err := workspace.NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	if got := wsCode(t, wsCall(t, Provider{Workspaces: restarted}, map[string]any{
		"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": oldTicket,
	})); got != "WORKSPACE_REBUILD_TICKET" {
		t.Fatalf("pre-restart ticket code = %s, want WORKSPACE_REBUILD_TICKET", got)
	}
}

func TestHostWorkspaceRelativePathAndArgumentShapes(t *testing.T) {
	validPaths := []string{
		"a.txt",
		"src/dir/file-name_1.go",
		strings.Repeat("a", 4096),
		strings.Repeat("文", 1365), // 4095 UTF-8 bytes
	}
	invalidPaths := []string{
		"",
		".",
		"..",
		"./a.txt",
		"a/./b.txt",
		"a/../b.txt",
		"a//b.txt",
		"/a.txt",
		"a.txt/",
		"a\\b.txt",
		"C:/a.txt",
		"C:a.txt",
		"dir/a:b.txt",
		".git/config",
		".git",
		".env",
		"dir/.env.local",
		".ssh/id_rsa",
		"dir/id_ed25519",
		"keys/cert.pem",
		"a\nb.txt",
		"a\x00b.txt",
		strings.Repeat("a", 4097),
		strings.Repeat("文", 1366), // 4098 UTF-8 bytes
	}
	for _, path := range validPaths {
		if !validWorkspaceRelativePath(path) {
			t.Fatalf("expected valid relative path of byte length %d", len(path))
		}
	}
	m, err := workspace.NewManager(shortTempDir(t))
	if err != nil {
		t.Fatal(err)
	}
	p := Provider{Workspaces: m}
	commit := strings.Repeat("a", 40)
	for _, path := range invalidPaths {
		if validWorkspaceRelativePath(path) {
			t.Fatalf("accepted invalid relative path: %q", path)
		}
		if got := wsCode(t, wsCall(t, p, map[string]any{
			"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": path, "maxBytes": 100,
		})); got != "INVALID_ARGUMENT" {
			t.Fatalf("READ with invalid path %q returned %s", path, got)
		}
	}

	argCases := []map[string]any{
		{},
		{"op": "NOPE"},
		{"op": nil},
		{"op": "AVAILABLE", "sessionId": wsSessionID},
		{"op": "PREPARE", "sessionId": wsSessionID},
		{"op": "PREPARE", "sessionId": "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", "threadId": wsThreadA},
		{"op": "PREPARE", "sessionId": int64(9007199254740993), "threadId": wsThreadA},
		{"op": "PREPARE", "sessionId": wsSessionID, "threadId": "01"},
		{"op": "PREPARE", "sessionId": wsSessionID, "threadId": "9223372036854775808"},
		{"op": "PREPARE", "sessionId": wsSessionID, "threadId": wsThreadA, "commit": commit},
		{"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": "abc"},
		{"op": "CAPTURE_READ_ONLY", "sessionId": wsSessionID, "threadId": wsThreadA},
		{"op": "CAPTURE_READ_ONLY", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": "bad"},
		{"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA},
		{"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": "bad"},
		{"op": "REBUILD", "sessionId": wsSessionID},
		{"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA},
		{"op": "REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": "bad"},
		{"op": "ARM_REBUILD", "sessionId": wsSessionID},
		{"op": "ARM_REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": wsOpOne},
		{"op": "FENCE_REBUILD", "sessionId": wsSessionID},
		{"op": "FENCE_REBUILD", "sessionId": wsSessionID, "threadId": wsThreadA, "ticket": wsOpOne},
		{"op": "MERGE_BASE", "sessionId": wsSessionID, "source": commit},
		{"op": "DIFF", "sessionId": wsSessionID, "from": commit},
		{"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": "a.txt"},
		{"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": "a.txt", "maxBytes": 0},
		{"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": "a.txt", "maxBytes": maxWorkspaceReadBytes + 1},
		{"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": "a.txt", "maxBytes": 1.5},
		{"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": "a.txt", "maxBytes": nil},
		{"op": "READ", "sessionId": wsSessionID, "commit": commit, "filePath": "a.txt", "maxBytes": "100"},
	}
	for index, args := range argCases {
		if got := wsCode(t, wsCall(t, p, args)); got != "INVALID_ARGUMENT" {
			t.Fatalf("arg case %d code = %s, want INVALID_ARGUMENT", index, got)
		}
	}

	executor := p.Capabilities()["host.workspace"]
	for _, raw := range []string{`null`, `[]`, `{"op":"PREPARE"} trailing`, `{"op":"AVAILABLE","op":"PREPARE"}`, `{broken`} {
		res, err := executor(context.Background(), runtime.CapabilityCall{InvocationID: "raw", Arguments: json.RawMessage(raw)}, runtime.CapabilityContext{})
		if err != nil || wsCode(t, res) != "INVALID_ARGUMENT" {
			t.Fatalf("raw %q accepted: %s err=%v", raw, res.Details, err)
		}
	}
	if got := wsCode(t, wsCall(t, Provider{}, map[string]any{"op": "AVAILABLE"})); got != "WORKSPACE_UNAVAILABLE" {
		t.Fatalf("nil manager code = %s", got)
	}
}

func TestHostWorkspaceErrorClassificationSeparatesContentAndRepoCorruption(t *testing.T) {
	id := "err-test"
	codeOf := func(err error) string {
		return wsCode(t, mapWorkspaceError(id, err))
	}
	if got := codeOf(fmt.Errorf("%w: %w", workspace.ErrWorkspaceUnhealthy, workspace.ErrUnsafeContent)); got != "WORKSPACE_UNSAFE_CONTENT" {
		t.Fatalf("multi-wrapped unsafe content mapped to %s, must not be rebuildable unhealthy", got)
	}
	if got := codeOf(fmt.Errorf("%w: %w", workspace.ErrWorkspaceUnhealthy, workspace.ErrUnsafeGitConfig)); got != "WORKSPACE_UNSAFE_CONTENT" {
		t.Fatalf("unsafe git config mapped to %s", got)
	}
	if got := codeOf(fmt.Errorf("%w: %w", workspace.ErrWorkspaceUnhealthy, workspace.ErrRepositoryCorrupt)); got != "WORKSPACE_REPOSITORY_CORRUPT" {
		t.Fatalf("repository corruption mapped to %s", got)
	}
	if got := codeOf(errors.New("git merge-base failed: exit status 128")); got != "WORKSPACE_UNAVAILABLE" {
		t.Fatalf("git operational failure mapped to %s", got)
	}
	if got := codeOf(workspace.ErrCommitUnavailable); got != "WORKSPACE_COMMIT_UNAVAILABLE" {
		t.Fatalf("commit unavailable mapped to %s", got)
	}

	// Real snapshot with a symlink escaping the worktree is unsafe content, not repo corruption/rebuild.
	m, err := workspace.NewManager(shortTempDir(t))
	if err != nil {
		t.Fatal(err)
	}
	p := Provider{Workspaces: m}
	var checkout struct {
		Directory string `json:"directory"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "PREPARE", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &checkout)
	outside := t.TempDir()
	if err := os.WriteFile(filepath.Join(outside, "secret.txt"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(checkout.Directory, "escape-link")); err != nil {
		t.Fatal(err)
	}
	got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": wsOpOne,
	}))
	if got != "WORKSPACE_UNSAFE_CONTENT" {
		t.Fatalf("escaping symlink snapshot code = %s, want WORKSPACE_UNSAFE_CONTENT", got)
	}

	// Output budget on details yields stable WORKSPACE_TOO_LARGE before protocol encoding.
	tiny := p.Capabilities()["host.workspace"]
	res, err := tiny(context.Background(), runtime.CapabilityCall{
		InvocationID: "budget", Arguments: []byte(`{"op":"AVAILABLE"}`), MaxOutputBytes: 8,
	}, runtime.CapabilityContext{})
	if err != nil || wsCode(t, res) != "WORKSPACE_TOO_LARGE" {
		t.Fatalf("budget overflow result = %s err=%v", res.Details, err)
	}
}
