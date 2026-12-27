package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// The workspace root is per-Environment under persistent card DataDir, not DistributionDir,
// so two environments sharing a card store do not mix roots and upgrades never delete files.
func TestOpenWorkspaceManagerPersistentEnvironmentIsolatedRoot(t *testing.T) {
	dataDir := t.TempDir()
	distributionA := t.TempDir()
	distributionB := t.TempDir()
	const envA = "123e4567-e89b-42d3-a456-426614174000"
	const envB = "123e4567-e89b-42d3-a456-426614174001"
	const sessionID = "11111111-2222-4333-8444-555555555555"
	const threadID = "66666666-7777-4888-8999-000000000000"

	mA, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: dataDir, DistributionDir: distributionA, EnvironmentID: envA,
	})
	if err != nil {
		t.Fatal(err)
	}
	mB, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: dataDir, DistributionDir: distributionB, EnvironmentID: envB,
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
	executors := productionCapabilities(nil, nil, nil, restarted)
	if executors["host.workspace"] == nil {
		t.Fatal("host.workspace missing from production capabilities")
	}
	wire, _ := json.Marshal(map[string]any{
		"op": "INSPECT", "sessionId": sessionID, "threadId": threadID,
	})
	result, err := executors["host.workspace"](ctx, runtime.CapabilityCall{
		InvocationID: "ws-persist", Arguments: wire, MaxOutputBytes: 1 << 20,
	}, runtime.CapabilityContext{})
	if err != nil || result.Error {
		t.Fatalf("production host.workspace INSPECT failed: %v %s", err, result.Details)
	}
	if _, err := os.Stat(filepath.Join(prepared.Directory, ".git")); err != nil {
		t.Fatalf("managed worktree .git link missing: %v", err)
	}

	if _, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: dataDir, EnvironmentID: "INVALID",
	}); err == nil {
		t.Fatal("non-canonical environment ID must be rejected")
	}
	if _, err := openWorkspaceManager(config.DaemonConfig{
		DataDir: "relative/path", EnvironmentID: envA,
	}); err == nil {
		t.Fatal("relative data directory must be rejected")
	}
}
