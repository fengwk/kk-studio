package ide

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// TestRecoveryControlChainSnapshot publishes into a new, private staging directory.
// IdeRecoveryControlChainTest hands only the resulting backups to a fresh daemon.
func TestRecoveryControlChainSnapshot(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unavailable on this platform")
	}
	root := os.Getenv("KK_TEST_RECOVERY_ROOT")
	actor, environment, deployment := int64(7), int64(88), "22222222-2222-4222-8222-222222222222"
	if root == "" {
		root = t.TempDir()
	} else {
		id := func(name string) int64 {
			v, err := strconv.ParseInt(os.Getenv(name), 10, 64)
			if err != nil || v <= 0 {
				t.Fatal(name)
			}
			return v
		}
		actor, environment, deployment = id("KK_TEST_ACTOR"), id("KK_TEST_ENVIRONMENT"), os.Getenv("KK_TEST_DEPLOYMENT")
	}
	workspace := filepath.Join(root, "workspace")
	if err := os.Mkdir(workspace, 0700); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(workspace, "original.txt")
	if err := os.WriteFile(file, []byte("disk"), 0600); err != nil {
		t.Fatal(err)
	}
	f := newExpiryFixture(t)
	cfg := f.cfg
	cfg.DataDir = filepath.Join(root, "snapshot")
	if err := os.Mkdir(cfg.DataDir, 0700); err != nil {
		t.Fatal(err)
	}
	cfg.EnvironmentID, cfg.DeploymentID = environment, deployment
	f.service.cfg = cfg
	cmd := openCommandForTest(workspace, expiryTestViewID, expiryTestClaimID)
	cmd.ActorId = &actor
	opened := f.service.HandleCommand(context.Background(), cmd)
	if !opened.GetOk() {
		t.Fatal("open failed")
	}
	// Split a UTF-8 character across the daemon's byte-range boundary.
	text := strings.Repeat("a", (256<<10)-1) + "草稿\r\n"
	f.host(opened, workspace, map[string]any{"ok": true, "complete": true,
		"documents": []map[string]string{{"path": file, "text": text}}})
	f.service.mu.Lock()
	view := f.service.views[expiryTestViewID]
	f.service.mu.Unlock()
	if complete, err := f.service.snapshotRecovery(context.Background(), view, true); err != nil || !complete {
		t.Fatalf("snapshot failed: %v", err)
	}
	f.manager.Crash()
	ctx, cancel := context.WithTimeout(t.Context(), closeOperationTimeout)
	defer cancel()
	if err := f.service.awaitReady(ctx); err != nil || f.service.GetViewState(expiryTestViewID) != nil {
		t.Fatalf("crash cleanup failed: %v", err)
	}
	backup, err := ReadRecoveryBackup(cfg, expiryTestViewID, defaultRecoveryQuota)
	if err != nil || backup == nil || backup.ActorID != actor || backup.Documents[0].Text != text {
		t.Fatalf("lost snapshot after crash: %v", err)
	}
	// Sort the crashed view onto page two without opening another 64 hosts.
	for i := range 64 {
		backup.ViewID = fmt.Sprintf("00000000-0000-4000-8000-%012d", i)
		backup.Documents[0].Text = "other"
		if _, err := WriteRecoveryBackup(cfg, *backup, defaultRecoveryQuota); err != nil {
			t.Fatal(err)
		}
	}
}
