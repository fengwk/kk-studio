package main

import (
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
)

func TestLocalSkillList(t *testing.T) {
	card := t.TempDir()
	store, err := skillstore.Open(card)
	if err != nil {
		t.Fatal(err)
	}
	identity := executionipc.Identity{ExecutionID: 42}
	grants := json.RawMessage(`{"operations":["skill.list"]}`)
	handler := withSkillList(nil, func(_ context.Context, id executionipc.Identity, r executionipc.Request) (json.RawMessage, error) {
		if id != identity || r.Operation != "cli.capabilities" || len(r.Args) != 0 {
			t.Fatalf("unexpected forward: %v %v", id, r)
		}
		return grants, nil
	}, store)
	call := func(args ...string) (json.RawMessage, error) {
		return handler(t.Context(), identity, executionipc.Request{Operation: "skill.list", Args: args})
	}
	for _, tc := range []struct {
		args       []string
		name, path string
	}{{nil, "builtin", ""}, {[]string{"builtin"}, "kk-cli", filepath.Join(card, "builtin", "kk-cli", "SKILL.md")}} {
		raw, err := call(tc.args...)
		var items []skillstore.Item
		if err != nil || json.Unmarshal(raw, &items) != nil || len(items) != 1 || items[0].Name != tc.name || items[0].Description == "" || items[0].Path != tc.path {
			t.Fatalf("list %v: %s %v", tc.args, raw, err)
		}
	}
	if _, err := call("unknown"); !errors.Is(err, executionipc.Diagnostic("skill package not found")) {
		t.Fatal(err)
	}
	grants = json.RawMessage(`{"operations":[]}`)
	if _, err := call(); !errors.Is(err, executionipc.ErrForbidden) {
		t.Fatalf("revoked: %v", err)
	}
	for _, args := range [][]string{{""}, {"a", "b"}} {
		if _, err := call(args...); !errors.Is(err, executionipc.ErrInvalidArguments) {
			t.Fatalf("invalid %v: %v", args, err)
		}
	}
}
