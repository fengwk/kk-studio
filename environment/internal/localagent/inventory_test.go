package localagent

import (
	"context"
	"errors"
	"io"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestInventoryUsesBoundedOneShotBridgeAndMapsSafeLabels(t *testing.T) {
	for _, tc := range []struct {
		name    string
		json    string
		kind    p.LocalInventoryResult_Kind
		partial bool
	}{
		{
			name:    "ok",
			json:    `{"status":"ok","partial":true,"items":[{"name":"review","description":"Review code"}]}`,
			kind:    p.LocalInventoryResult_OK,
			partial: true,
		},
		{
			name: "unsupported",
			json: `{"status":"unsupported","partial":false,"items":[]}`,
			kind: p.LocalInventoryResult_UNSUPPORTED,
		},
		{
			name: "unavailable",
			json: `{"status":"unavailable","partial":false,"items":[]}`,
			kind: p.LocalInventoryResult_UNAVAILABLE,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cwd := t.TempDir()
			bridge := newFakeBridge(t)
			supervisor := &fakeSupervisor{process: bridge}
			host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
			if err != nil {
				t.Fatal(err)
			}
			go func() {
				_, _ = io.WriteString(bridge.toHost, tc.json+"\n")
				_ = bridge.toHost.Close()
				close(bridge.exited)
			}()
			result, err := host.Inventory(t.Context(), "claude", cwd, "skills")
			if err != nil || result.GetKind() != tc.kind || result.GetPartial() != tc.partial {
				t.Fatalf("inventory: result=%v err=%v", result, err)
			}
			if len(supervisor.specs) != 1 || !reflect.DeepEqual(supervisor.specs[0].Args, []string{filepath.Join(cwd, "bridge.mjs"), "--inventory", "claude", cwd, "skills"}) {
				t.Fatalf("unexpected bridge invocation: %v", supervisor.specs)
			}
			if tc.kind == p.LocalInventoryResult_OK {
				item := result.GetItems()[0]
				if item.GetName() != "review" || item.GetDescription() != "Review code" {
					t.Fatalf("item fields were not mapped: %v", item)
				}
			}
		})
	}
}

func TestInventoryRejectsInvalidInputWithoutLaunching(t *testing.T) {
	cwd := t.TempDir()
	for _, tc := range []struct {
		runtime string
		cwd     string
		kind    string
	}{
		{runtime: "unknown", cwd: cwd, kind: "skills"},
		{runtime: "claude", cwd: "relative", kind: "skills"},
		{runtime: "claude", cwd: cwd, kind: "unknown"},
	} {
		supervisor := &fakeSupervisor{}
		host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
		if err != nil {
			t.Fatal(err)
		}
		result, err := host.Inventory(t.Context(), tc.runtime, tc.cwd, tc.kind)
		if err != nil || result.GetKind() != p.LocalInventoryResult_UNSUPPORTED || len(supervisor.specs) != 0 {
			t.Fatalf("invalid inventory input should be unsupported without launch: result=%v err=%v specs=%v", result, err, supervisor.specs)
		}
	}
}

func TestInventoryRejectsMalformedBridgeResponses(t *testing.T) {
	for _, response := range []string{
		`not-json`,
		`{"status":"unknown","partial":false,"items":[]}`,
		`{"status":"ok","partial":false}`,
		`{"status":"unsupported","partial":false,"items":[{"name":"leak"}]}`,
		`{"status":"ok","partial":false,"items":[{"name":"bad\u0000"}]}`,
		`{"status":"ok","partial":false,"items":[{"name":"ok","description":"` + strings.Repeat("x", p.MaxInventoryDescriptionRunes+1) + `"}]}`,
	} {
		cwd := t.TempDir()
		bridge := newFakeBridge(t)
		supervisor := &fakeSupervisor{process: bridge}
		host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			_, _ = io.WriteString(bridge.toHost, response+"\n")
			_ = bridge.toHost.Close()
			close(bridge.exited)
		}()
		if _, err := host.Inventory(t.Context(), "claude", cwd, "skills"); err == nil {
			t.Fatalf("malformed inventory response accepted: %s", response)
		}
	}
}

func TestInventoryHonorsContextDeadline(t *testing.T) {
	cwd := t.TempDir()
	bridge := newFakeBridge(t)
	supervisor := &fakeSupervisor{process: bridge}
	host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	if _, err := host.Inventory(ctx, "claude", cwd, "skills"); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected bounded timeout, got %v", err)
	}
}

func (*startTestHost) Inventory(context.Context, string, string, string) (*p.LocalInventoryResult, error) {
	return &p.LocalInventoryResult{Kind: p.LocalInventoryResult_OK, Partial: true, Items: []*p.LocalInventoryItem{{Name: "review", Description: "Review code"}}}, nil
}

func TestInventoryWithoutControlID(t *testing.T) {
	service := startTestService(t, &startTestHost{}, 1)
	request := &p.LocalTurnControl{RequestId: "inventory-request", Action: &p.LocalTurnControl_Inventory{Inventory: &p.LocalInventoryQuery{Runtime: "claude", Cwd: t.TempDir(), Kind: "skills"}}}
	result := service.Control(t.Context(), Route{Instance: "instance", Generation: "generation"}, request, false)
	if result.RunId != nil || result.RequestId != request.RequestId || result.GetInventory().GetKind() != p.LocalInventoryResult_OK || !result.GetInventory().GetPartial() || len(result.GetInventory().GetItems()) != 1 || result.GetInventory().GetItems()[0].GetName() != "review" {
		t.Fatalf("unexpected inventory result: %v", result)
	}
}

type failingInventoryHost struct{ *startTestHost }

func (*failingInventoryHost) Inventory(context.Context, string, string, string) (*p.LocalInventoryResult, error) {
	return nil, errors.New("inventory failed")
}

func TestInventoryHostFailureIsUnavailable(t *testing.T) {
	service := startTestService(t, &failingInventoryHost{startTestHost: &startTestHost{}}, 1)
	request := &p.LocalTurnControl{RequestId: "inventory-failure", Action: &p.LocalTurnControl_Inventory{Inventory: &p.LocalInventoryQuery{Runtime: "claude", Cwd: t.TempDir(), Kind: "tools"}}}
	result := service.Control(t.Context(), Route{Instance: "instance", Generation: "generation"}, request, false)
	if result.ErrorCode != "" || result.GetInventory().GetKind() != p.LocalInventoryResult_UNAVAILABLE {
		t.Fatalf("host failure should be unavailable inventory result: %v", result)
	}
}
