package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

func TestPluginResultDelivery(t *testing.T) {
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
	var downloads atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		downloads.Add(1)
		if r.URL.Path == "/bad" {
			io.WriteString(w, "wrong")
			return
		}
		io.WriteString(w, "right")
	}))
	defer server.Close()
	sum := sha256.Sum256([]byte("right"))
	item := func(path string) string {
		return `{"type":"download","url":"` + server.URL + path + `","headers":{},"size":"5","sha256":"` + hex.EncodeToString(sum[:]) + `","mimeType":"text/plain"}`
	}
	good := item("/good")
	for _, tc := range []struct {
		name, payload string
		requests      int32
	}{
		{"null", `{"contents":[` + good + `],"error":null}`, 0},
		{"inline", `{"contents":[` + good + `,{"type":"binary","data":"%%%","mimeType":"image/png"}],"error":false}`, 1},
		{"second-download", `{"contents":[` + good + `,` + item("/bad") + `],"error":false}`, 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			downloads.Store(0)
			storage, err := temp.Open(t.TempDir(), e2eDeploymentID, e2eEnvironmentID)
			if err != nil {
				t.Fatal(err)
			}
			identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
			call := func(payload string) (json.RawMessage, error) {
				handler := executionTools(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
					return json.RawMessage(payload), nil
				}, nil, networks, nil, nil, storage)
				return handler(t.Context(), identity, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"user:demo", "--tool", "run"}})
			}
			old, err := call(`{"contents":[` + good + `],"error":true}`)
			var result struct{ Contents []struct{ Text string } }
			if err != nil || json.Unmarshal(old, &result) != nil || len(result.Contents) != 1 || downloads.Load() != 1 {
				t.Fatalf("old result=%s err=%v", old, err)
			}
			path := result.Contents[0].Text
			root := filepath.Dir(filepath.Dir(path))
			downloads.Store(0)
			out, err := call(tc.payload)
			if tc.name == "second-download" {
				if err != nil || string(out) != `{"issue":"the tool finished, but its result could not be saved; the call was not retried"}` {
					t.Errorf("issue=%s err=%v", out, err)
				}
			} else if err == nil || out != nil {
				t.Errorf("out=%s err=%v", out, err)
			}
			if downloads.Load() != tc.requests {
				t.Errorf("downloads=%d want %d", downloads.Load(), tc.requests)
			}
			if entries, err := os.ReadDir(root); err != nil || len(entries) != 1 {
				t.Errorf("remaining entries=%v err=%v", entries, err)
			}
			blocker, err := storage.Reserve(identity.CWD, "reserved", temp.Quota-5)
			if err != nil {
				t.Fatal(err)
			}
			if err := blocker.Close(); err != nil {
				t.Fatal(err)
			}
			if data, err := os.ReadFile(path); err != nil || string(data) != "right" {
				t.Fatalf("old result=%q err=%v", data, err)
			}
		})
	}
}
