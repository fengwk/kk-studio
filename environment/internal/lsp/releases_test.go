package lsp

import (
	"context"
	"flag"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

func TestPinnedReleases(t *testing.T) {
	targets := map[platform]string{
		{"linux", "amd64"}: "linux-amd64.tar.gz", {"linux", "arm64"}: "linux-arm64.tar.gz",
		{"darwin", "amd64"}: "macos-amd64.tar.gz", {"darwin", "arm64"}: "macos-arm64.tar.gz",
		{"windows", "amd64"}: "windows-amd64.zip",
	}
	released := map[string]bool{
		"clangd": true, "gopls": true, "pyright": true, "typescript-language-server": true,
	}
	count := 0
	for _, item := range localManifest() {
		id := item.server.ID
		for target, file := range targets {
			a, ok := item.assets[target]
			want := released[id] && !(id == "clangd" && target == (platform{"linux", "arm64"}))
			if ok != want {
				t.Fatalf("%s %v: planned=%t, want %t", id, target, ok, want)
			}
			if !ok {
				continue
			}
			count++
			prefix := "https://github.com/fengwk/kk-lsp/releases/download/" + id + "-v" + a.Version + "-kk."
			suffix, pinned := strings.CutPrefix(a.URL, prefix)
			revision, name, _ := strings.Cut(suffix, "/")
			rev, err := strconv.ParseUint(revision, 10, 32)
			if !a.valid() || !pinned || err != nil || rev == 0 || name != id+"-"+file ||
				(target.os == "windows") != (a.Format == "zip") {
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

var releaseDownloadDir = flag.String("lsp-download-dir", "", "stage pinned Linux amd64 LSP archives")
var localTurnDataDir = flag.String("lsp-local-turn-data-dir", "", "install the pinned TypeScript package into a Local-turn test Daemon card")

// The Web production-chain fixture uses a verified release, staged before the CLI query.
func TestStageTypeScriptForLocalTurn(t *testing.T) {
	if *localTurnDataDir == "" {
		t.Skip("requires a Local-turn fixture card")
	}
	const id = "typescript-language-server"
	a, ok := releaseAssets(id)[currentPlatform]
	node := os.Getenv("KK_LSP_TEST_NODE")
	if !ok || !filepath.IsAbs(*localTurnDataDir) || !filepath.IsAbs(node) || !isExecutable(node) {
		t.Fatal("a supported release, absolute fixture card and trusted Node executable are required")
	}
	archives := t.TempDir()
	downloadPinnedArchive(t, archives, a)
	service := testLocal(t, LocalOptions{
		DataDir: *localTurnDataDir, HTTPClient: &http.Client{Transport: releaseFiles(archives)},
		TrustedTools: map[string]string{"kk-node": node},
	}, nil, localManifest())
	info, changed, err := service.Install(t.Context(), id)
	if err != nil || !changed || info.Status != available || info.Source != managedSource {
		t.Fatalf("stage managed TypeScript package: %+v %v", info, err)
	}
}

// Only the download phase inherits the host's outbound network settings.
func TestDownloadLinuxReleaseArchives(t *testing.T) {
	if *releaseDownloadDir == "" {
		t.Skip("use linux-lsp-interop.sh to stage official downloads")
	}
	if currentPlatform != (platform{"linux", "amd64"}) || !filepath.IsAbs(*releaseDownloadDir) {
		t.Fatal("requires Linux amd64 and an absolute staging directory")
	}
	for _, item := range localManifest() {
		a, ok := item.assets[currentPlatform]
		if !ok {
			continue
		}
		t.Run(item.server.ID, func(t *testing.T) {
			downloadPinnedArchive(t, *releaseDownloadDir, a)
		})
	}
}

func downloadPinnedArchive(t *testing.T, dir string, a asset) {
	t.Helper()
	if !a.valid() {
		t.Fatal("invalid pinned asset")
	}
	path := filepath.Join(dir, filepath.Base(a.URL))
	cmd := exec.CommandContext(t.Context(), "/usr/bin/curl", "-qfSsL",
		"--proto", "=https", "--proto-redir", "=https", "--retry", "3",
		"--connect-timeout", "15", "--retry-max-time", "300", "--max-time", "240",
		"--output", path, a.URL)
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("download: %v\n%s", err, output)
	}
	if digest, err := fileDigest(t.Context(), path); err != nil || digest != a.SHA256 {
		t.Fatalf("archive SHA-256 verification failed: %v", err)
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

// Record real server starts without replacing native process supervision.
type releaseSupervisor struct {
	native.Supervisor
	started []native.ManagedProcess
}

func (s *releaseSupervisor) Start(ctx context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	process, err := s.Supervisor.Start(ctx, spec)
	if err == nil {
		s.started = append(s.started, process)
	}
	return process, err
}

func TestLinuxReleaseQueries(t *testing.T) {
	dir := os.Getenv("KK_LSP_TEST_ARCHIVES")
	if dir == "" {
		t.Skip("requires pinned linux-amd64 archives")
	}
	if runtime.GOOS != "linux" || runtime.GOARCH != "amd64" || !filepath.IsAbs(dir) {
		t.Fatal("requires Linux amd64 and an absolute archives directory")
	}
	tools := map[string]string{"kk-node": os.Getenv("KK_LSP_TEST_NODE"), "go": os.Getenv("KK_LSP_TEST_GO")}
	for _, tool := range tools {
		if !filepath.IsAbs(tool) || !isExecutable(tool) {
			t.Fatal("trusted absolute Node 24 and Go >=1.26 paths required")
		}
	}
	for _, tc := range []struct{ id, main, target, source, definition, config, settings string }{
		// A named import would itself declare a ZoomPrice symbol after price.ts is deleted.
		{"typescript-language-server", "main.ts", "price.ts", "import * as price from './price';\nprice.ZoomPrice();\n", "export function ZoomPrice() { return 42; }\n", "tsconfig.json", `{"include":["*.ts"]}`},
		{"pyright", "main.py", "price.py", "from price import ZoomPrice\nZoomPrice()\n", "def ZoomPrice():\n    return 42\n", "pyrightconfig.json", `{"include":["."]}`},
		{"gopls", "main.go", "price/price.go", "package main\nimport \"example.com/probe/price\"\nfunc main() { price.ZoomPrice() }\n", "package price\nfunc ZoomPrice() int { return 42 }\n", "go.mod", "module example.com/probe\n\ngo 1.26.0\n"},
		{"clangd", "main.cpp", "price.h", "#include \"price.h\"\nint main() { return ZoomPrice(); }\n", "/* 😀 */ inline int ZoomPrice() { return 42; }\n\n", "compile_flags.txt", "-xc++\n-std=c++17\n"},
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
			options := LocalOptions{
				DataDir: data, HTTPClient: &http.Client{Transport: releaseFiles(dir)}, TrustedTools: tools,
				Environment: []string{
					"HOME=" + home, "PATH=/usr/bin:/bin",
					"GOPROXY=off", "GOSUMDB=off", "GOENV=off", "GOWORK=off",
					"GOCACHE=" + filepath.Join(home, "cache"), "GOPATH=" + filepath.Join(home, "go"),
					"NODE_OPTIONS=--require=./project-preload.js",
				},
			}
			processes := &releaseSupervisor{Supervisor: supervisor}
			s := testLocal(t, options, processes, localManifest())
			info, changed, err := s.Install(ctx, tc.id)
			if err != nil || !changed || info.Status != available || info.Source != managedSource {
				t.Fatalf("install: %+v %v", info, err)
			}
			main, target := filepath.Join(root, tc.main), filepath.Join(root, tc.target)
			before := tc.source[:strings.LastIndex(tc.source, "ZoomPrice")]
			args := []string{main, strconv.Itoa(1 + strings.Count(before, "\n")), strconv.Itoa(len(before) - strings.LastIndexByte(before, '\n'))}
			openTarget := func() {
				t.Helper()
				if _, err := s.Query(ctx, executionipc.LSPGotoDefinition, []string{target, "1", "1"}); err != nil {
					t.Fatal(err)
				}
			}
			if tc.id != "typescript-language-server" {
				openTarget()
			}
			definition := func(service *Service) string {
				t.Helper()
				result, err := service.Query(ctx, executionipc.LSPGotoDefinition, args)
				if err != nil || !strings.Contains(result, target+":") {
					t.Fatalf("definition: %q %v", result, err)
				}
				return result
			}
			result := definition(s)
			if tc.id == "typescript-language-server" {
				if want := target + ":1:17"; result != want {
					t.Fatalf("cold definition: %q, want %q", result, want)
				}
				// Only now open the target overlay for the external deletion check.
				openTarget()
			}
			symbols, err := s.Query(ctx, executionipc.LSPWorkspaceSymbols, []string{main, "ZoomPrice"})
			if err != nil || !strings.Contains(symbols, "ZoomPrice") || !strings.Contains(symbols, tc.target) {
				t.Fatalf("symbols: %q %v", symbols, err)
			}
			t.Logf("%s; %s", result, symbols)
			if tc.id == "typescript-language-server" {
				// Both files are open. Delete the definition externally, without
				// a daemon change callback, and query from the surviving caller.
				if !strings.Contains(symbols, pathURI(target)) {
					t.Fatalf("missing symbol before deletion: %q", symbols)
				}
				if err := os.Remove(target); err != nil {
					t.Fatal(err)
				}
				got, err := s.Query(ctx, executionipc.LSPWorkspaceSymbols, []string{main, "ZoomPrice"})
				if err != nil || got != "No symbols found" {
					t.Fatalf("symbols after deletion: %q %v", got, err)
				}
				if err := s.Close(); err != nil {
					t.Fatal(err)
				}
				if len(processes.started) != 1 {
					t.Fatalf("definition and symbol queries started %d servers, want one", len(processes.started))
				}
				if _, err := processes.started[0].Wait(ctx); err != nil {
					t.Fatalf("server exit after service close: %v", err)
				}

				// Reopen the same installation so uninstall still stops a live server.
				writeFixture(t, target, []byte(tc.definition))
				s = testLocal(t, options, supervisor, localManifest())
				if got := definition(s); got != result {
					t.Fatalf("definition after restart: %q, want %q", got, result)
				}
			}
			if tc.id == "clangd" {
				// The caller and header overlays are both open. Move the
				// definition on disk without changing size or mtime, then
				// require the first lookup to return the new exact position.
				prefix, _, _ := strings.Cut(tc.definition, "ZoomPrice")
				column := utf8.RuneCountInString(prefix) + 1
				if want := fmt.Sprintf("%s:1:%d", target, column); result != want {
					t.Fatalf("initial definition: %q, want %q", result, want)
				}
				before, err := os.Stat(target)
				if err != nil {
					t.Fatal(err)
				}
				writeFixture(t, target, []byte("\n"+strings.TrimSuffix(tc.definition, "\n")))
				if err := os.Chtimes(target, before.ModTime(), before.ModTime()); err != nil {
					t.Fatal(err)
				}
				after, err := os.Stat(target)
				if err != nil || after.Size() != before.Size() || !after.ModTime().Equal(before.ModTime()) {
					t.Fatalf("fixture size/mtime changed: %v", err)
				}
				result, err = s.Query(ctx, executionipc.LSPGotoDefinition, args)
				if want := fmt.Sprintf("%s:2:%d", target, column); err != nil || result != want {
					t.Fatalf("definition after external edit: %q %v, want %q", result, err, want)
				}
			}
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
