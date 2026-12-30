package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/temp"
)

// Observe the first publication at the next write boundary, before cancellation or quota failure.
type toolWriteContext struct {
	context.Context
	beforeWrite func()
}

func (c toolWriteContext) Err() error {
	c.beforeWrite()
	return c.Context.Err()
}

func TestMaterializeToolResultRollsBackOnlyUndeliveredFiles(t *testing.T) {
	for _, mode := range []string{"cancel", "quota"} {
		t.Run(mode, func(t *testing.T) {
			cwd := t.TempDir()
			storage, err := temp.Open(t.TempDir(), "00000000-0000-4000-8000-000000000001", 1)
			if err != nil {
				t.Fatal(err)
			}
			const item = `{"type":"binary","data":"YQ==","mimeType":"image/png"}`
			old, err := materializeToolResult(t.Context(), storage, cwd, json.RawMessage(`{"contents":[`+item+`],"error":true}`), false, nil)
			if err != nil {
				t.Fatal(err)
			}
			var result struct{ Contents []struct{ Text string } }
			if err := json.Unmarshal(old, &result); err != nil || len(result.Contents) != 1 {
				t.Fatalf("old result=%s err=%v", old, err)
			}
			path := result.Contents[0].Text
			root := filepath.Dir(filepath.Dir(path))
			oldID := filepath.Base(filepath.Dir(path))
			if mode == "quota" {
				release, err := storage.AcquireRead(oldID)
				if err != nil {
					t.Fatal(err)
				}
				defer release()
			}
			// Reserve without writing: leave one byte free for the first item.
			blocker, err := storage.Reserve(cwd, "reserved", temp.Quota-2)
			if err != nil {
				t.Fatal(err)
			}
			defer func() {
				if err := blocker.Close(); err != nil {
					t.Error(err)
				}
			}()
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			writes := 0
			var firstID string
			observed := toolWriteContext{ctx, func() {
				writes++
				if writes != 2 {
					return
				}
				entries, err := os.ReadDir(root)
				if err != nil {
					t.Fatal(err)
				}
				for _, entry := range entries {
					if entry.Name() != oldID && entry.Name() != blocker.ID() {
						firstID = entry.Name()
						if data, err := os.ReadFile(filepath.Join(root, firstID, filepath.Base(path))); err != nil || string(data) != "a" {
							t.Fatalf("first item=%q err=%v", data, err)
						}
					}
				}
				if mode == "cancel" {
					cancel()
				}
			}}
			out, err := materializeToolResult(observed, storage, cwd, json.RawMessage(`{"contents":[`+item+`,`+item+`],"error":false}`), false, nil)
			if err == nil || out != nil || writes != 2 || firstID == "" {
				t.Fatalf("out=%s err=%v writes=%d first=%s", out, err, writes, firstID)
			}
			if entries, err := os.ReadDir(root); err != nil || len(entries) != 2 {
				t.Errorf("remaining entries=%v err=%v", entries, err)
			}
			if _, err := os.Lstat(filepath.Join(root, firstID)); !os.IsNotExist(err) {
				t.Errorf("first item remains: %v", err)
			}
			if err := blocker.Grow(1); err != nil {
				t.Errorf("quota not released: %v", err)
			}
			if data, err := os.ReadFile(path); err != nil || string(data) != "a" {
				t.Fatalf("old item=%q err=%v", data, err)
			}
		})
	}
}
