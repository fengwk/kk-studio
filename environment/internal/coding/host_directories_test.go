package coding

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// Pages contain immediate directory names only. A keyset cursor cannot reintroduce earlier entries.
func TestHostDirectoryPicker(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	for i := 0; i < directoryPageSize+2; i++ {
		if err := os.Mkdir(filepath.Join(home, fmt.Sprintf("job %03d", i)), 0700); err != nil {
			t.Fatal(err)
		}
	}
	file := filepath.Join(home, "private.txt")
	if err := os.WriteFile(file, []byte("not directory metadata"), 0600); err != nil {
		t.Fatal(err)
	}
	read := func(args map[string]string) (hostDirectoryPage, bool) {
		t.Helper()
		call := runtime.CapabilityCall{InvocationID: "picker", Arguments: mustJSON(args)}
		result, err := browseDirectories(context.Background(), call, runtime.CapabilityContext{})
		if err != nil {
			t.Fatal(err)
		}
		var page hostDirectoryPage
		if !result.Error {
			if len(result.Contents) != 0 {
				t.Fatal("unexpected file contents")
			}
			if err := json.Unmarshal(result.Details, &page); err != nil {
				t.Fatal(err)
			}
		}
		return page, result.Error
	}
	first, failed := read(map[string]string{})
	if failed || first.Path != filepath.ToSlash(home) || first.Parent != filepath.ToSlash(filepath.Dir(home)) || len(first.Roots) == 0 || !first.HasMore || len(first.Directories) != directoryPageSize || first.Directories[0] != "job 000" {
		t.Fatalf("unexpected first page: %+v", first)
	}
	last, failed := read(map[string]string{"path": first.Path, "after": first.Directories[directoryPageSize-1]})
	if failed || last.HasMore || len(last.Directories) != 2 || last.Directories[0] != "job 064" || last.Directories[1] != "job 065" {
		t.Fatalf("unexpected final page: %+v", last)
	}
	empty, failed := read(map[string]string{"path": filepath.Join(home, first.Directories[0])})
	if failed || empty.Directories == nil || len(empty.Directories) != 0 || empty.Parent != first.Path {
		t.Fatal("empty child must be selectable")
	}
	for _, path := range []string{file, "relative", filepath.Join(home, "missing")} {
		if _, failed := read(map[string]string{"path": path}); !failed {
			t.Fatal("accepted a non-directory")
		}
	}
}
