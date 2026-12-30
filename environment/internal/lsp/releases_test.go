package lsp

import (
	"context"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

func TestPinnedReleases(t *testing.T) {
	targets := map[platform]string{
		{"linux", "amd64"}: "linux-amd64.tar.gz", {"linux", "arm64"}: "linux-arm64.tar.gz",
		{"darwin", "amd64"}: "macos-amd64.tar.gz", {"darwin", "arm64"}: "macos-arm64.tar.gz",
		{"windows", "amd64"}: "windows-amd64.zip",
	}
	versions := map[string]string{
		"clangd": "22.1.6", "gopls": "0.22.0", "pyright": "1.1.407", "typescript-language-server": "4.3.4",
	}
	count := 0
	for _, item := range localManifest() {
		id := item.server.ID
		for target, file := range targets {
			a, ok := item.assets[target]
			want := versions[id] != "" && !(id == "clangd" && target == (platform{"linux", "arm64"}))
			if ok != want {
				t.Fatalf("%s %v: planned=%t, want %t", id, target, ok, want)
			}
			if !ok {
				continue
			}
			count++
			url := "https://github.com/fengwk/kk-lsp/releases/download/" + id + "-v" + versions[id] + "-kk.1/" + id + "-" + file
			if !a.valid() || a.URL != url || a.Version != versions[id] || (target.os == "windows") != (a.Format == "zip") {
				t.Fatalf("bad asset: %v %+v", target, a)
			}
		}
		for target := range item.assets {
			if targets[target] == "" {
				t.Fatalf("unverified %s target: %v", id, target)
			}
		}
	}
	if count != 19 {
		t.Fatalf("release assets: %d", count)
	}
}

// Opt in with a directory containing the official release archives. Installation
// still checks the pinned digest; no test request can leave this transport.
type releaseFiles string

func (dir releaseFiles) RoundTrip(req *http.Request) (*http.Response, error) {
	file, err := os.Open(filepath.Join(string(dir), filepath.Base(req.URL.Path)))
	if err != nil {
		return nil, err
	}
	return &http.Response{StatusCode: http.StatusOK, Body: file, Header: http.Header{}}, nil
}

func TestLinuxReleaseQueries(t *testing.T) {
	dir := os.Getenv("KK_LSP_TEST_ARCHIVES")
	if dir == "" || runtime.GOOS != "linux" || runtime.GOARCH != "amd64" {
		t.Skip("requires pinned linux-amd64 archives")
	}
	tools := map[string]string{"kk-node": os.Getenv("KK_LSP_TEST_NODE"), "go": os.Getenv("KK_LSP_TEST_GO")}
	for _, tool := range tools {
		if !filepath.IsAbs(tool) || !isExecutable(tool) {
			t.Fatal("trusted absolute Node 24 and Go >=1.26 paths required")
		}
	}
	for _, tc := range []struct{ id, main, target, source, definition, config, settings string }{
		{"typescript-language-server", "main.ts", "price.ts", "import { ZoomPrice } from './price';\nZoomPrice();\n", "export function ZoomPrice() { return 42; }\n", "tsconfig.json", `{"include":["*.ts"]}`},
		{"pyright", "main.py", "price.py", "from price import ZoomPrice\nZoomPrice()\n", "def ZoomPrice():\n    return 42\n", "pyrightconfig.json", `{"include":["."]}`},
		{"gopls", "main.go", "price/price.go", "package main\nimport \"example.com/probe/price\"\nfunc main() { price.ZoomPrice() }\n", "package price\nfunc ZoomPrice() int { return 42 }\n", "go.mod", "module example.com/probe\n\ngo 1.26.0\n"},
		{"clangd", "main.cpp", "price.h", "#include \"price.h\"\nint main() { return ZoomPrice(); }\n", "inline int ZoomPrice() { return 42; }\n", "compile_flags.txt", "-xc++\n-std=c++17\n"},
	} {
		t.Run(tc.id, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 90*time.Second)
			defer cancel()
			root, home := t.TempDir(), t.TempDir()
			for file, text := range map[string]string{tc.main: tc.source, tc.target: tc.definition, tc.config: tc.settings} {
				writeFixture(t, filepath.Join(root, file), []byte(text))
			}
			if tc.id == "typescript-language-server" {
				// Even a discoverable project SDK must not override the pinned one.
				sdk := filepath.Join(root, "node_modules", "typescript")
				writeFixture(t, filepath.Join(sdk, "package.json"), []byte(`{"version":"5.8.3"}`))
				writeFixture(t, filepath.Join(sdk, "lib", "tsserver.js"), []byte(`throw new Error("workspace SDK was selected");`))
			}
			supervisor, err := native.NewSupervisor()
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := supervisor.Close(context.Background()); err != nil {
					t.Error(err)
				}
			})
			data := t.TempDir()
			s := testLocal(t, LocalOptions{
				DataDir: data, HTTPClient: &http.Client{Transport: releaseFiles(dir)}, TrustedTools: tools,
				Environment: []string{
					"HOME=" + home, "PATH=/usr/bin:/bin",
					"GOPROXY=off", "GOSUMDB=off", "GOENV=off", "GOWORK=off",
					"GOCACHE=" + filepath.Join(home, "cache"), "GOPATH=" + filepath.Join(home, "go"),
					"NODE_OPTIONS=--require=./project-preload.js",
				},
			}, supervisor, localManifest())
			info, changed, err := s.Install(ctx, tc.id)
			if err != nil || !changed || info.Status != available {
				t.Fatalf("install: %+v %v", info, err)
			}
			main, target := filepath.Join(root, tc.main), filepath.Join(root, tc.target)
			before := tc.source[:strings.LastIndex(tc.source, "ZoomPrice")]
			args := []string{main, strconv.Itoa(1 + strings.Count(before, "\n")), strconv.Itoa(len(before) - strings.LastIndexByte(before, '\n'))}
			if _, err := s.Query(ctx, executionipc.LSPGotoDefinition, []string{target, "1", "1"}); err != nil {
				t.Fatal(err)
			}
			result, err := s.Query(ctx, executionipc.LSPGotoDefinition, args)
			if err != nil || !strings.Contains(result, target+":") {
				t.Fatalf("definition: %q %v", result, err)
			}
			symbols, err := s.Query(ctx, executionipc.LSPWorkspaceSymbols, []string{main, "ZoomPrice"})
			if err != nil || !strings.Contains(symbols, "ZoomPrice") || !strings.Contains(symbols, tc.target) {
				t.Fatalf("symbols: %q %v", symbols, err)
			}
			t.Logf("%s; %s", result, symbols)
			info, changed, err = s.Uninstall(ctx, tc.id)
			if err != nil || !changed || info.Status != notInstalled || s.Support(main).Available {
				t.Fatalf("uninstall: %+v %v", info, err)
			}
			if _, err := os.Stat(filepath.Join(data, "lsp", tc.id)); !os.IsNotExist(err) {
				t.Fatalf("package remaining: %v", err)
			}
		})
	}
}
