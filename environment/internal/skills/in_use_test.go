package skills

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func writeLocalTurnRecord(t *testing.T, cardRoot string, state, evidence int, exit *bool) string {
	t.Helper()
	dir := filepath.Join(cardRoot, "local-turns")
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	record := map[string]any{
		"Format": 1,
		"Authorization": map[string]any{
			"execution_id":       uuid.New(),
			"daemon_instance_id": uuid.New(),
			"route_generation":   uuid.New(),
			"issued_at_millis":   time.Now().UnixMilli(),
		},
		"State":           state,
		"NoStartEvidence": evidence,
		"Ack":             0,
		"Last":            0,
		"Floor":           0,
		"Events":          []any{},
		"Requests":        map[string]any{},
		"Expires":         time.Now().Add(time.Hour).UTC().Format(time.RFC3339Nano),
	}
	if exit != nil {
		record["Exit"] = map[string]any{"confirmed": *exit}
	}
	data, err := json.Marshal(record)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, uuid.New()+".json")
	if err := native.WritePrivateFile(path, data); err != nil {
		t.Fatal(err)
	}
	return path
}

func setupInUseSkill(t *testing.T) (string, ManifestEntry, string) {
	t.Helper()
	repo, dir := newFixtureRepo(t, "main")
	const repository = "https://github.com/example/in-use.git"
	cardRoot, entry, installed := installTestSkill(t, repo, dir, repository, "Alpha")
	if installed.ContentHash != entry.ContentHash {
		t.Fatalf("installed hash %s != manifest %s", installed.ContentHash, entry.ContentHash)
	}
	writeFixtureFile(t, dir, "skills/alpha/file.txt", "new\n", 0o644)
	commit2 := commitFixture(t, repo, "update alpha")
	return cardRoot, entry, commit2.String()
}

func TestSkillMutationsRejectLocalTurnInUse(t *testing.T) {
	ctx := context.Background()
	t.Run("active turn", func(t *testing.T) {
		cardRoot, entry, commit2 := setupInUseSkill(t)
		path := writeLocalTurnRecord(t, cardRoot, 2, 0, nil)
		defer func() { _ = os.Remove(path) }()
		if _, err := executeJSON(t, ctx, cardRoot, Request{Action: "list"}); err != nil {
			t.Fatalf("list during active turn: %v", err)
		}
		if _, err := executeJSON(t, ctx, cardRoot, Request{Action: "check"}); err != nil {
			t.Fatalf("check during active turn: %v", err)
		}
		_, err := executeJSON(t, ctx, cardRoot, Request{
			Action: "update", Names: []string{"Alpha"}, Commit: commit2,
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireErrorCode(t, err, "SKILL_IN_USE")
		var domain *Error
		if !errors.As(err, &domain) {
			t.Fatalf("update error = %v, want domain error", err)
		}
		if domain.Status != 409 {
			t.Fatalf("update status = %d, want 409", domain.Status)
		}
		_, err = executeJSON(t, ctx, cardRoot, Request{
			Action: "remove", Names: []string{"Alpha"},
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireErrorCode(t, err, "SKILL_IN_USE")
		state, err := readManifestForTest(cardRoot)
		requireNoError(t, err)
		if len(state.entries) != 1 || state.entries[0].ContentHash != entry.ContentHash {
			t.Fatalf("manifest changed during rejected mutation: %#v", state.entries)
		}
		content, err := os.ReadFile(filepath.Join(cardRoot, "skills", entry.Directory, "file.txt"))
		requireNoError(t, err)
		if string(content) != "old\n" {
			t.Fatalf("skill content changed: %q", content)
		}
		if _, err := os.Stat(filepath.Join(cardRoot, ".skills-txn", "intent.json")); !os.IsNotExist(err) {
			t.Fatalf("rejected mutation left a transaction intent: %v", err)
		}
	})
	t.Run("unconfirmed exit", func(t *testing.T) {
		cardRoot, entry, commit2 := setupInUseSkill(t)
		unconfirmed := false
		path := writeLocalTurnRecord(t, cardRoot, 4, 0, &unconfirmed)
		defer func() { _ = os.Remove(path) }()
		_, err := executeJSON(t, ctx, cardRoot, Request{
			Action: "update", Names: []string{"Alpha"}, Commit: commit2,
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireErrorCode(t, err, "SKILL_IN_USE")
		_, err = executeJSON(t, ctx, cardRoot, Request{
			Action: "remove", Names: []string{"Alpha"},
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireErrorCode(t, err, "SKILL_IN_USE")
	})
	t.Run("confirmed exit allows mutation", func(t *testing.T) {
		cardRoot, entry, commit2 := setupInUseSkill(t)
		confirmed := true
		path := writeLocalTurnRecord(t, cardRoot, 5, 0, &confirmed)
		defer func() { _ = os.Remove(path) }()
		updated, err := executeJSON(t, ctx, cardRoot, Request{
			Action: "update", Names: []string{"Alpha"}, Commit: commit2,
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireNoError(t, err)
		item := requireItem(t, updated, "Alpha")
		if item.Status != StatusInstalled || item.Commit != commit2 || item.ContentHash == entry.ContentHash {
			t.Fatalf("updated item = %#v", item)
		}
		removed, err := executeJSON(t, ctx, cardRoot, Request{
			Action: "remove", Names: []string{"Alpha"},
			Expected: map[string]string{"Alpha": item.ContentHash},
		})
		requireNoError(t, err)
		if requireItem(t, removed, "Alpha").Status != StatusRemoved {
			t.Fatalf("remove result = %#v", removed.Items)
		}
	})
	t.Run("no-start evidence allows mutation", func(t *testing.T) {
		cardRoot, entry, commit2 := setupInUseSkill(t)
		path := writeLocalTurnRecord(t, cardRoot, 1, 2, nil)
		defer func() { _ = os.Remove(path) }()
		updated, err := executeJSON(t, ctx, cardRoot, Request{
			Action: "update", Names: []string{"Alpha"}, Commit: commit2,
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireNoError(t, err)
		if requireItem(t, updated, "Alpha").Status != StatusInstalled {
			t.Fatalf("update result = %#v", updated.Items)
		}
	})
	t.Run("unverifiable journal rejects mutation", func(t *testing.T) {
		cardRoot, entry, commit2 := setupInUseSkill(t)
		dir := filepath.Join(cardRoot, "local-turns")
		requireNoError(t, native.EnsurePrivateDirectory(dir))
		requireNoError(t, native.WritePrivateFile(filepath.Join(dir, uuid.New()+".json"), []byte("{")))
		_, err := executeJSON(t, ctx, cardRoot, Request{
			Action: "update", Names: []string{"Alpha"}, Commit: commit2,
			Expected: map[string]string{"Alpha": entry.ContentHash},
		})
		requireErrorCode(t, err, "SKILL_IN_USE")
	})
}
