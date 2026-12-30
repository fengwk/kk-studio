package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"google.golang.org/protobuf/proto"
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

// The workspace root lives in the card DataDir that each Environment owns, not in DistributionDir,
// so environments do not mix roots and upgrades never delete files.
func TestOpenWorkspaceManagerPersistentEnvironmentIsolatedRoot(t *testing.T) {
	dataDir := shortTempDir(t)
	distributionA := t.TempDir()
	distributionB := t.TempDir()
	const envA int64 = 101
	const envB int64 = 102
	const sessionID int64 = 201
	const threadID int64 = 202

	mA, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: dataDir, DistributionDir: distributionA, EnvironmentID: envA,
	})
	if err != nil {
		t.Fatal(err)
	}
	mB, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: shortTempDir(t), DistributionDir: distributionB, EnvironmentID: envB,
	})
	if err != nil {
		t.Fatal(err)
	}
	if mA == mB {
		t.Fatal("distinct environment configs must not share a manager")
	}

	ctx := context.Background()
	prepared, err := mA.Prepare(ctx, sessionID, threadID)
	if err != nil {
		t.Fatalf("Prepare A: %v", err)
	}
	statusB, err := mB.Inspect(ctx, sessionID, threadID)
	if err != nil {
		t.Fatalf("Inspect B: %v", err)
	}
	if statusB.Reason != "NOT_PREPARED" {
		t.Fatalf("environment B saw environment A repository: %+v", statusB)
	}

	// Simulate program upgrade wiping DistributionDir and starting a new process against DataDir.
	if err := os.RemoveAll(distributionA); err != nil {
		t.Fatal(err)
	}
	restarted, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: dataDir, DistributionDir: t.TempDir(), EnvironmentID: envA,
	})
	if err != nil {
		t.Fatal(err)
	}
	statusA, err := restarted.Inspect(ctx, sessionID, threadID)
	if err != nil || !statusA.Healthy || statusA.Commit != prepared.Commit || statusA.Directory != prepared.Directory {
		t.Fatalf("restart/upgrade lost managed workspace: %+v err=%v", statusA, err)
	}

	// The production capability map executes on the singleton manager wired for this daemon.
	executors := productionCapabilities(nil, nil, nil, restarted, nil)
	if executors["host.workspace"] == nil {
		t.Fatal("host.workspace missing from production capabilities")
	}
	wire, _ := json.Marshal(map[string]any{
		"op": "INSPECT", "sessionId": "201", "threadId": "202",
	})
	result, err := executors["host.workspace"](ctx, runtime.CapabilityCall{
		InvocationID: "305", Arguments: wire, MaxOutputBytes: 1 << 20,
	}, runtime.CapabilityContext{})
	if err != nil || result.Error {
		t.Fatalf("production host.workspace INSPECT failed: %v %s", err, result.Details)
	}
	if _, err := os.Stat(filepath.Join(prepared.Directory, ".git")); err != nil {
		t.Fatalf("managed worktree .git link missing: %v", err)
	}

	if _, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: "relative/path", EnvironmentID: envA,
	}); err == nil {
		t.Fatal("relative data directory must be rejected")
	}
}

func invokeHostWorkspaceEnvelope(t *testing.T, underTest *productionRuntimeUnderTest, invocation string, budget int64, args map[string]any) *protocol.CapabilityResult {
	t.Helper()
	wire, err := json.Marshal(args)
	if err != nil {
		t.Fatal(err)
	}
	underTest.connection.send(&protocol.Envelope{
		MessageType: protocol.MessageType_INVOKE, EnvironmentId: proto.Int64(e2eEnvironmentID), InvocationId: proto.String(invocation),
		Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{
			CapabilityId: proto.String("host.workspace"), ArgumentsJson: proto.String(string(wire)),
			TimeoutMillis: proto.Int64(0), MaxOutputBytes: proto.Int64(budget),
			ImageInputTier: imageTier(protocol.ImageInputTier_P720),
		}},
	})
	waitInvocationTerminal(t, underTest, invocation)
	waitInvocationFrame(t, underTest, invocation, func(envelope *protocol.Envelope) bool {
		return envelope.MessageType == protocol.MessageType_EXECUTION_EXITED
	})
	frames := invocationFrames(underTest.connection.frames(), invocation)
	if countInvocationFrames(frames, invocation, protocol.MessageType_COMPLETED) != 1 ||
		countInvocationFrames(frames, invocation, protocol.MessageType_FAILED, protocol.MessageType_CANCELLED) != 0 {
		t.Fatalf("host.workspace terminal frames = %v", frames)
	}
	for _, frame := range frames {
		if completed := frame.GetCompleted(); completed != nil {
			return completed.GetResult()
		}
	}
	t.Fatal("missing COMPLETED result")
	return nil
}

// Drive real daemon INVOKE decoding, budget checks and protocol result encoding (1 MiB details cap).
func TestHostWorkspaceThroughProductionRuntimeEnvelope(t *testing.T) {
	underTest := newProductionRuntimeUnderTest(t)
	sessionID := "9007199254740993"
	threadID := "9007199254740994"

	prepared := invokeHostWorkspaceEnvelope(t, underTest, "306", 1<<20, map[string]any{
		"op": "PREPARE", "sessionId": sessionID, "threadId": threadID,
	})
	if prepared.GetError() {
		t.Fatalf("PREPARE failed: %s", prepared.GetDetailsJson())
	}
	var checkout struct {
		Directory string `json:"directory"`
		Commit    string `json:"commit"`
	}
	if err := json.Unmarshal([]byte(prepared.GetDetailsJson()), &checkout); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(checkout.Directory, "empty.txt"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	large := bytes.Repeat([]byte{0x5A}, 512*1024)
	if err := os.WriteFile(filepath.Join(checkout.Directory, "large.bin"), large, 0o600); err != nil {
		t.Fatal(err)
	}
	snap := invokeHostWorkspaceEnvelope(t, underTest, "307", 1<<20, map[string]any{
		"op": "SNAPSHOT", "sessionId": sessionID, "threadId": threadID, "operationId": "99999999-aaaa-4bbb-8ccc-dddddddddddd",
	})
	if snap.GetError() {
		t.Fatalf("SNAPSHOT failed: %s", snap.GetDetailsJson())
	}
	var snapView struct {
		Commit string `json:"commit"`
	}
	if err := json.Unmarshal([]byte(snap.GetDetailsJson()), &snapView); err != nil {
		t.Fatal(err)
	}

	emptyRead := invokeHostWorkspaceEnvelope(t, underTest, "308", 1<<20, map[string]any{
		"op": "READ", "sessionId": sessionID, "commit": snapView.Commit, "filePath": "empty.txt", "maxBytes": 1024,
	})
	if emptyRead.GetError() || !strings.Contains(emptyRead.GetDetailsJson(), `"data":""`) {
		t.Fatalf("zero-byte READ envelope mismatch: %s", emptyRead.GetDetailsJson())
	}

	largeRead := invokeHostWorkspaceEnvelope(t, underTest, "309", 2<<20, map[string]any{
		"op": "READ", "sessionId": sessionID, "commit": snapView.Commit, "filePath": "large.bin", "maxBytes": 512 * 1024,
	})
	if largeRead.GetError() || len(largeRead.GetDetailsJson()) > 1<<20 {
		t.Fatalf("512 KiB READ must fit 1 MiB details cap: error=%v bytes=%d", largeRead.GetError(), len(largeRead.GetDetailsJson()))
	}
	var largeView struct {
		Size int    `json:"size"`
		Data string `json:"data"`
	}
	if err := json.Unmarshal([]byte(largeRead.GetDetailsJson()), &largeView); err != nil {
		t.Fatal(err)
	}
	decoded, err := base64.StdEncoding.DecodeString(largeView.Data)
	if err != nil || largeView.Size != len(large) || !bytes.Equal(decoded, large) {
		t.Fatalf("large READ payload mismatch: size=%d err=%v", largeView.Size, err)
	}

	tinyBudget := invokeHostWorkspaceEnvelope(t, underTest, "310", 64, map[string]any{
		"op": "INSPECT", "sessionId": sessionID, "threadId": threadID,
	})
	if !tinyBudget.GetError() || !strings.Contains(tinyBudget.GetDetailsJson(), "WORKSPACE_TOO_LARGE") {
		t.Fatalf("tiny details budget must return WORKSPACE_TOO_LARGE: %s", tinyBudget.GetDetailsJson())
	}
}
