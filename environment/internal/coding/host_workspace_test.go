package coding

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/workspace"
)

const (
	wsSessionID = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
	wsThreadA   = "22222222-2222-4222-8222-222222222222"
	wsThreadB   = "33333333-3333-4333-8333-333333333333"
	wsOpOne     = "44444444-4444-4444-8444-444444444444"
	wsOpTwo     = "55555555-5555-4555-8555-555555555555"
)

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

func TestHostWorkspaceLifecycleAndMaterialOperations(t *testing.T) {
	m, err := workspace.NewManager(t.TempDir())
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
	if checkout.Directory == "" || len(checkout.Commit) != 40 {
		t.Fatalf("unexpected checkout: %+v", checkout)
	}
	if _, err := os.Stat(checkout.Directory); err != nil {
		t.Fatalf("prepared directory missing: %v", err)
	}

	var status workspaceStatusView
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadA,
	}), &status)
	if status.Commit == nil || status.UnavailableReason != nil || status.Directory != checkout.Directory {
		t.Fatalf("healthy inspect mismatch: %+v", status)
	}

	content := "hello workspace\n"
	if err := os.WriteFile(filepath.Join(checkout.Directory, "notes.txt"), []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	var snap1, snap1Again, snap2 struct {
		Commit string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": wsOpOne,
	}), &snap1)
	if err := os.WriteFile(filepath.Join(checkout.Directory, "notes.txt"), []byte("later write\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": wsOpOne,
	}), &snap1Again)
	if snap1.Commit != snap1Again.Commit {
		t.Fatalf("snapshot operation key not idempotent: %s vs %s", snap1.Commit, snap1Again.Commit)
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": wsOpTwo,
	}), &snap2)
	if snap1.Commit == snap2.Commit {
		t.Fatal("new snapshot after later write must produce a new commit")
	}

	var common struct {
		Commit *string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "MERGE_BASE", "sessionId": wsSessionID, "source": checkout.Commit, "target": snap2.Commit,
	}), &common)
	if common.Commit == nil || *common.Commit != checkout.Commit {
		t.Fatalf("mergeBase = %+v, want %s", common, checkout.Commit)
	}

	var readBack struct {
		Size int    `json:"size"`
		Data string `json:"data"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": snap1.Commit, "filePath": "notes.txt", "maxBytes": 1024,
	}), &readBack)
	decoded, err := base64.StdEncoding.DecodeString(readBack.Data)
	if err != nil || readBack.Size != len(content) || string(decoded) != content {
		t.Fatalf("read material mismatch: size=%d data=%q err=%v", readBack.Size, decoded, err)
	}

	wsOK(t, wsCall(t, p, map[string]any{
		"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": snap1.Commit,
	}), &checkout)
	if err := os.WriteFile(filepath.Join(checkout.Directory, "fork.txt"), []byte("forked\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	var forkSnap struct {
		Commit string `json:"commit"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadB, "operationId": wsOpOne,
	}), &forkSnap)
	var diff struct {
		Changes []workspaceChangeView `json:"changes"`
	}
	wsOK(t, wsCall(t, p, map[string]any{
		"op": "DIFF", "sessionId": wsSessionID, "from": snap1.Commit, "to": forkSnap.Commit,
	}), &diff)
	if len(diff.Changes) != 1 || diff.Changes[0].Path != "fork.txt" || diff.Changes[0].Kind != "ADDED" {
		t.Fatalf("unexpected diff: %+v", diff.Changes)
	}

	// Missing commits are stable WORKSPACE_COMMIT_UNAVAILABLE failures, never null mergeBase.
	for _, args := range []map[string]any{
		{"op": "MERGE_BASE", "sessionId": wsSessionID, "source": snap1.Commit, "target": strings.Repeat("9", 40)},
		{"op": "DIFF", "sessionId": wsSessionID, "from": strings.Repeat("9", 40), "to": snap1.Commit},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("9", 40), "filePath": "notes.txt", "maxBytes": 100},
		{"op": "FORK", "sessionId": wsSessionID, "threadId": "66666666-6666-4666-8666-666666666666", "commit": strings.Repeat("9", 40)},
	} {
		if got := wsCode(t, wsCall(t, p, args)); got != "WORKSPACE_COMMIT_UNAVAILABLE" {
			t.Fatalf("missing commit code = %s for %v, want WORKSPACE_COMMIT_UNAVAILABLE", got, args["op"])
		}
	}

	// Empty mergeBase result maps to a null commit (used when kernel reports "", nil for unrelated roots).
	emptyBase := workspaceCommitResult("call", 1<<20, "", true)
	var emptyPayload struct {
		Commit *string `json:"commit"`
	}
	if emptyBase.Error || json.Unmarshal(emptyBase.Details, &emptyPayload) != nil || emptyPayload.Commit != nil {
		t.Fatalf("empty mergeBase must serialize as null commit: %+v", emptyBase)
	}

	// Size limit on read and output budget produce stable errors without raw details.
	if got := wsCode(t, wsCall(t, p, map[string]any{
		"op": "READ", "sessionId": wsSessionID, "commit": snap1.Commit, "filePath": "notes.txt", "maxBytes": 3,
	})); got != "WORKSPACE_TOO_LARGE" {
		t.Fatalf("oversized read code = %s, want WORKSPACE_TOO_LARGE", got)
	}
	tiny := Provider{Workspaces: m}.Capabilities()["host.workspace"]
	budgetResult, err := tiny(context.Background(), runtime.CapabilityCall{
		InvocationID: "budget", Arguments: []byte(`{"op":"AVAILABLE"}`), MaxOutputBytes: 8,
	}, runtime.CapabilityContext{})
	if err != nil || !budgetResult.Error || !strings.Contains(string(budgetResult.Details), "WORKSPACE_TOO_LARGE") {
		t.Fatalf("output budget overflow must report WORKSPACE_TOO_LARGE: %v %s", err, budgetResult.Details)
	}
}

func TestHostWorkspaceStrictShapeValidation(t *testing.T) {
	m, err := workspace.NewManager(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p := Provider{Workspaces: m}
	cases := []map[string]any{
		{},
		{"op": "NOPE"},
		{"op": nil},
		{"op": "AVAILABLE", "extra": true},
		{"op": "PREPARE", "sessionId": wsSessionID},
		{"op": "PREPARE", "sessionId": "NOT-A-UUID", "threadId": wsThreadA},
		{"op": "PREPARE", "sessionId": strings.ToUpper(wsSessionID), "threadId": wsThreadA},
		{"op": "PREPARE", "sessionId": wsSessionID, "threadId": nil},
		{"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": "abc123"},
		{"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": strings.ToUpper(strings.Repeat("a", 40))},
		{"op": "SNAPSHOT", "sessionId": wsSessionID, "threadId": wsThreadA, "operationId": "key"},
		{"op": "MERGE_BASE", "sessionId": wsSessionID, "source": strings.Repeat("a", 40)},
		{"op": "DIFF", "sessionId": wsSessionID, "from": strings.Repeat("a", 40), "to": strings.Repeat("b", 39)},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "/etc/passwd", "maxBytes": 100},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a\nb", "maxBytes": 100},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a.txt", "maxBytes": 0},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a.txt", "maxBytes": maxWorkspaceReadBytes + 1},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a.txt", "maxBytes": 1.5},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a.txt", "maxBytes": nil},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a.txt", "maxBytes": "100"},
		{"op": "READ", "sessionId": wsSessionID, "commit": strings.Repeat("a", 40), "filePath": "a.txt", "maxBytes": 100, "path": "also"},
	}
	for index, args := range cases {
		if got := wsCode(t, wsCall(t, p, args)); got != "INVALID_ARGUMENT" {
			t.Fatalf("case %d expected INVALID_ARGUMENT, got %s: %v", index, got, args)
		}
	}
	// Invalid raw JSON and non-object JSON are rejected as INVALID_ARGUMENT.
	executor := p.Capabilities()["host.workspace"]
	for _, raw := range []string{`null`, `[]`, `{"op":"PREPARE"} trailing`, `{"op":"PREPARE","sessionId":"x","sessionId":"y"}`, `{broken`} {
		res, err := executor(context.Background(), runtime.CapabilityCall{InvocationID: "raw", Arguments: json.RawMessage(raw)}, runtime.CapabilityContext{})
		if err != nil || wsCode(t, res) != "INVALID_ARGUMENT" {
			t.Fatalf("raw %q accepted: %s err=%v", raw, res.Details, err)
		}
	}

	if got := wsCode(t, wsCall(t, Provider{}, map[string]any{"op": "AVAILABLE"})); got != "WORKSPACE_UNAVAILABLE" {
		t.Fatalf("nil workspace manager code = %s, want WORKSPACE_UNAVAILABLE", got)
	}
}
