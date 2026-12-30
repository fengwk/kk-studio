package lsp

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/sourcegraph/jsonrpc2"
)

func testPackage(t *testing.T, format, name string) []byte {
	t.Helper()
	var out bytes.Buffer
	body := []byte("fixture executable bytes")
	if format == "zip" {
		w := zip.NewWriter(&out)
		h := &zip.FileHeader{Name: name}
		h.SetMode(0755)
		f, err := w.CreateHeader(h)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := f.Write(body); err != nil {
			t.Fatal(err)
		}
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
	} else {
		gz := gzip.NewWriter(&out)
		w := tar.NewWriter(gz)
		if err := w.WriteHeader(&tar.Header{Name: name, Mode: 0755, Size: int64(len(body))}); err != nil {
			t.Fatal(err)
		}
		if _, err := w.Write(body); err != nil {
			t.Fatal(err)
		}
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
		if err := gz.Close(); err != nil {
			t.Fatal(err)
		}
	}
	return out.Bytes()
}

func testManifest(server *httptest.Server, format string, body []byte) []catalogEntry {
	return []catalogEntry{{server: ServerConfig{ID: "jdtls", Command: []string{"jdtls"}, Extensions: []string{".java"}, RootMarkers: []string{"pom.xml"}}, assets: map[platform]asset{currentPlatform: {
		Version: "fixture", URL: server.URL, Format: format, Entry: "bin/jdtls.exe", SHA256: fmt.Sprintf("%x", sha256.Sum256(body)),
	}}}}
}

func testLocal(t *testing.T, options LocalOptions, processes native.Supervisor, manifest []catalogEntry) *Service {
	t.Helper()
	s, err := newLocalService(options, processes, PoolOptions{}, manifest)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := s.Close(); err != nil {
			t.Error(err)
		}
	})
	return s
}

func writeFixture(t *testing.T, path string, body []byte) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, body, 0700); err != nil {
		t.Fatal(err)
	}
}

func TestLocalTypeScript_TwoWorkspaceSessionsStayIsolated(t *testing.T) {
	first := testLocal(t, LocalOptions{DataDir: t.TempDir()}, nil, localManifest())
	second := testLocal(t, LocalOptions{DataDir: t.TempDir()}, nil, localManifest())
	a, releaseA := first.currentService()
	defer releaseA()
	b, releaseB := second.currentService()
	defer releaseB()
	if a == nil || b == nil || a == b || a.Pool == b.Pool {
		t.Fatal("separate Environment owners must have independent LSP sessions and pools")
	}

	keys := make(map[string]bool)
	for _, marker := range []string{"tsconfig.json", "jsconfig.json", "package.json"} {
		workspace := t.TempDir()
		file := filepath.Join(workspace, "src", "index.ts")
		writeFixture(t, filepath.Join(workspace, marker), []byte("{}"))
		writeFixture(t, file, []byte("export const value = 1;"))
		server, err := a.Discovery.RequireServer(file)
		if err != nil || server.ID != "typescript-language-server" {
			t.Fatalf("TypeScript server: %q %v", server.ID, err)
		}
		if !slices.Equal(server.Extensions, []string{".ts", ".tsx", ".js", ".jsx", ".mts", ".cts", ".mjs", ".cjs"}) {
			t.Fatalf("TypeScript extensions: %v", server.Extensions)
		}
		root, err := a.Discovery.WorkspaceRoot(server, file)
		if err != nil || root != workspace {
			t.Fatalf("%s root: %q %v, want %q", marker, root, err, workspace)
		}
		key := poolKey(root, server)
		if keys[key] {
			t.Fatal("different workspace sessions resolved to the same pool key")
		}
		keys[key] = true
	}
}

func TestLocalCatalogTrustedSystem(t *testing.T) {
	ctx := t.Context()
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	program := filepath.Join(root, "approved", "clangd.exe")
	body := []byte("approved version")
	writeFixture(t, program, body)
	writeFixture(t, filepath.Join(root, "workspace", "clangd"), []byte("untrusted"))
	options := LocalOptions{DataDir: root, Environment: []string{"PATH=" + filepath.Join(root, "workspace")}}
	s := testLocal(t, options, nil, localManifest())
	list, err := s.List(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var ids []string
	for _, info := range list {
		ids = append(ids, info.ID)
		if info.Status != unavailable || info.Reason != "NO_INSTALL_PLAN" || info.Source != "" {
			t.Fatalf("unexpected inventory: %+v", info)
		}
	}
	if !slices.Equal(ids, []string{"clangd", "gopls", "jdtls", "pyright", "rust-analyzer", "typescript-language-server"}) {
		t.Fatal(ids)
	}
	options.System = map[string]SystemVersion{"clangd": {Path: program, Version: "fixture", SHA256: fmt.Sprintf("%x", sha256.Sum256(body))}}
	s = testLocal(t, options, nil, localManifest())
	info, changed, err := s.Install(ctx, "clangd")
	if err != nil || changed || info.Status != available || info.Source != systemSource || info.Version != "fixture" {
		t.Fatalf("install = %+v %t %v", info, changed, err)
	}
	info, changed, err = s.Uninstall(ctx, "clangd")
	if err != nil || changed || info.Source != systemSource {
		t.Fatalf("uninstall = %+v %t %v", info, changed, err)
	}
	writeFixture(t, program, []byte("modified"))
	info, found, err := s.StatusForPath(ctx, filepath.Join(root, "main.C"))
	if err != nil || !found || info.Source != systemSource || info.Status != unavailable || info.Reason != "INTEGRITY_FAILED" {
		t.Fatalf("status = %+v %t %v", info, found, err)
	}
}

func TestLocalInstallSerialAndVerified(t *testing.T) {
	body := testPackage(t, "tar.gz", "bin/jdtls.exe")
	var gets atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gets.Add(1)
		_, _ = w.Write(body)
	}))
	defer server.Close()
	options := LocalOptions{DataDir: t.TempDir(), HTTPClient: server.Client()}
	manifest := testManifest(server, "tar.gz", body)
	s := testLocal(t, options, nil, manifest)
	var changed atomic.Int32
	var wg sync.WaitGroup
	for range 2 {
		wg.Go(func() {
			info, updated, err := s.Install(t.Context(), "jdtls")
			if err != nil || info.Status != available || info.Source != managedSource {
				t.Errorf("install = %+v %t %v", info, updated, err)
			}
			if updated {
				changed.Add(1)
			}
		})
	}
	wg.Wait()
	if changed.Load() != 1 || gets.Load() != 1 {
		t.Fatalf("changes=%d downloads=%d", changed.Load(), gets.Load())
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = testLocal(t, options, nil, manifest)
	if !s.Support("Example.java").Available {
		t.Fatal("published version not discovered after restart")
	}
	c, e, _ := s.current.service.lookup("jdtls")
	writeFixture(t, filepath.Join(c.packageDir(e), "payload", "bin", "jdtls.exe"), []byte("modified"))
	if info, updated, err := s.Install(t.Context(), "jdtls"); err == nil || updated || info.Reason != "INTEGRITY_FAILED" || gets.Load() != 1 {
		t.Fatalf("repair = %+v %t %v", info, updated, err)
	}
}

func TestLocalInstallFailuresDoNotPublish(t *testing.T) {
	for _, mode := range []string{"checksum", "archive path", "cancel"} {
		t.Run(mode, func(t *testing.T) {
			name := "bin/jdtls.exe"
			if mode == "archive path" {
				name = "../escape"
			}
			body := testPackage(t, "tar.gz", name)
			entered := make(chan struct{})
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if mode == "cancel" {
					w.WriteHeader(http.StatusOK)
					w.(http.Flusher).Flush()
					close(entered)
					<-r.Context().Done()
					return
				}
				_, _ = w.Write(body)
			}))
			defer server.Close()
			manifest := testManifest(server, "tar.gz", body)
			if mode == "checksum" {
				bad := manifest[0].assets[currentPlatform]
				bad.SHA256 = strings.Repeat("0", 64)
				manifest[0].assets[currentPlatform] = bad
			}
			root := t.TempDir()
			s := testLocal(t, LocalOptions{DataDir: root, HTTPClient: server.Client()}, nil, manifest)
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			defer cancel()
			done := make(chan error, 1)
			go func() {
				_, changed, err := s.Install(ctx, "jdtls")
				if changed {
					t.Error("failed install reported a change")
				}
				done <- err
			}()
			if mode == "cancel" {
				select {
				case <-entered:
					cancel()
				case <-ctx.Done():
					t.Fatal("download did not start")
				}
			}
			err := <-done
			if err == nil || mode == "cancel" && !errors.Is(err, context.Canceled) || mode == "checksum" && !strings.Contains(err.Error(), "checksum") || mode == "archive path" && !strings.Contains(err.Error(), "extraction") {
				t.Fatalf("%s: install error = %v", mode, err)
			}
			assertInstallNotPublished(t, s, root)
		})
	}
}

type downloadTransport struct{ body io.ReadCloser }

func (tr downloadTransport) RoundTrip(*http.Request) (*http.Response, error) {
	return &http.Response{StatusCode: http.StatusOK, Body: tr.body, ContentLength: -1}, nil
}

type interruptedBody struct {
	cancel  context.CancelFunc
	readErr error
	closed  bool
}

func (b *interruptedBody) Read(p []byte) (int, error) {
	// Cancel after contextReader's pre-read check, before the transport returns.
	n := copy(p, "partial")
	if b.cancel != nil {
		b.cancel()
	}
	return n, b.readErr
}

func (b *interruptedBody) Close() error {
	b.closed = true
	return nil
}

func TestLocalInstallInterruptedBody(t *testing.T) {
	for _, tc := range []struct {
		name    string
		cancel  bool
		readErr error
	}{
		{"cancel with read error", true, io.ErrUnexpectedEOF},
		{"cancel with EOF", true, io.EOF},
		{"read error without cancellation", false, io.ErrUnexpectedEOF},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			body := &interruptedBody{readErr: tc.readErr}
			if tc.cancel {
				body.cancel = cancel
			}
			root := t.TempDir()
			client := &http.Client{Transport: downloadTransport{body}}
			manifest := testManifest(&httptest.Server{URL: "https://lsp.invalid/package"}, "zip", []byte("complete"))
			s := testLocal(t, LocalOptions{DataDir: root, HTTPClient: client}, nil, manifest)
			_, changed, err := s.Install(ctx, "jdtls")
			if changed || !body.closed || errors.Is(err, context.Canceled) != tc.cancel {
				t.Errorf("install changed=%t closed=%t error=%v", changed, body.closed, err)
			}
			if tc.readErr != io.EOF && !errors.Is(err, tc.readErr) {
				t.Errorf("lost body read error: %v", err)
			}
			assertInstallNotPublished(t, s, root)
		})
	}
}

func assertInstallNotPublished(t *testing.T, s *Service, root string) {
	t.Helper()
	if info, _, err := s.StatusForPath(t.Context(), "Example.java"); err != nil || info.Status != notInstalled {
		t.Fatalf("status = %+v %v", info, err)
	}
	if entries, err := os.ReadDir(filepath.Join(root, "lsp")); err != nil || len(entries) != 1 || entries[0].Name() != "jdtls" {
		t.Fatalf("staging residue: %v %v", entries, err)
	}
}

func TestLocalUninstallKeepsFilesOnUnconfirmedExit(t *testing.T) {
	body := testPackage(t, "zip", "bin/jdtls.exe")
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(body) }))
	defer server.Close()
	cleanupFailure := errors.New("termination not confirmed")
	processes := &fakeSupervisor{terminateErr: cleanupFailure}
	s, err := newLocalService(LocalOptions{DataDir: t.TempDir(), HTTPClient: server.Client()}, processes, PoolOptions{}, testManifest(server, "zip", body))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := s.Close(); !errors.Is(err, cleanupFailure) {
			t.Errorf("close = %v", err)
		}
	})
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	if _, _, err := s.Install(ctx, "jdtls"); err != nil {
		t.Fatal(err)
	}
	lease, err := s.current.service.Pool.Lease(ctx, filepath.Join(t.TempDir(), "Example.java"))
	if err != nil {
		t.Fatal(err)
	}
	lease.Release()
	for range 2 {
		if _, changed, err := s.Uninstall(ctx, "jdtls"); changed || !errors.Is(err, cleanupFailure) {
			t.Fatalf("uninstall changed=%t error=%v", changed, err)
		}
		if !s.Support("Example.java").Available {
			t.Fatal("unconfirmed exit removed the package")
		}
	}
}

func TestLocalQueryUninstallInterlock(t *testing.T) {
	body := testPackage(t, "zip", "bin/jdtls.exe")
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(body) }))
	defer server.Close()
	entered, startGate := make(chan struct{}, 1), make(chan struct{})
	var open sync.Once
	releaseStart := func() { open.Do(func() { close(startGate) }) }
	defer releaseStart()
	processes := &fakeSupervisor{startEntered: entered, startGate: startGate}
	s := testLocal(t, LocalOptions{DataDir: t.TempDir(), HTTPClient: server.Client()}, processes, testManifest(server, "zip", body))
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	// Query resolves symlinks before leasing. Keep the original path for Query,
	// but use the canonical repository root for direct leases and assertions.
	newRepo := func() (dir, root string) {
		t.Helper()
		dir = t.TempDir()
		// Don't inherit the checkout's Maven root.
		if err := os.Mkdir(filepath.Join(dir, ".git"), 0700); err != nil {
			t.Fatal(err)
		}
		root, err := filepath.EvalSymlinks(dir)
		if err != nil {
			t.Fatal(err)
		}
		return dir, root
	}
	dir, root := newRepo()
	writeFixture(t, filepath.Join(dir, "pom.xml"), nil)
	path := filepath.Join(dir, "src", "Example.java")
	writeFixture(t, path, []byte("class Example {}\n"))
	if _, err := s.Query(ctx, executionipc.LSPGotoDefinition, []string{path, "1", "1"}); err == nil {
		t.Fatal("missing package permitted query")
	}
	if _, _, err := s.Install(ctx, "jdtls"); err != nil {
		t.Fatal(err)
	}
	type leaseResult struct {
		lease *Lease
		err   error
	}
	leased := make(chan leaseResult, 1)
	go func() {
		l, err := s.current.service.Pool.Lease(ctx, filepath.Join(root, "src", "Example.java"))
		leased <- leaseResult{l, err}
	}()
	select {
	case <-entered:
	case <-ctx.Done():
		t.Fatal("startup did not begin")
	}
	if _, _, err := s.Uninstall(ctx, "jdtls"); !errors.Is(err, ErrInUse) {
		t.Fatalf("starting uninstall = %v", err)
	}
	releaseStart()
	result := <-leased
	if result.err != nil {
		t.Fatal(result.err)
	}
	defer result.lease.Release()
	// Only the first launch has a waiter. Later launches must not block cleanup.
	processes.startEntered = nil
	if _, _, err := s.Uninstall(ctx, "jdtls"); !errors.Is(err, ErrInUse) {
		t.Fatalf("in-flight uninstall = %v", err)
	}
	defined, err := s.Query(ctx, executionipc.LSPGotoDefinition, []string{path, "1", "1"})
	if err != nil || !strings.HasSuffix(defined, "target.go:3:5") {
		t.Fatalf("definition = %q %v", defined, err)
	}
	otherDir, otherRoot := newRepo()
	other := filepath.Join(otherDir, "Other.java")
	writeFixture(t, other, []byte("class Other {}\n"))
	another, err := s.current.service.Pool.Lease(ctx, filepath.Join(otherRoot, "Other.java"))
	if err != nil {
		t.Fatal(err)
	}
	defer another.Release()
	if another.Client == result.lease.Client || processes.lastSpec.Directory != otherRoot || result.lease.Client.root != root || processes.starts != 2 {
		t.Fatalf("project roots: first=%q want %q, second=%q want %q, reused=%t, starts=%d",
			result.lease.Client.root, root, processes.lastSpec.Directory, otherRoot, another.Client == result.lease.Client, processes.starts)
	}
	params := json.RawMessage(`{"type":"Error","message":"Failed to import projects: untrusted detail"}`)
	result.lease.Client.handleRequest(ctx, nil, &jsonrpc2.Request{Method: "language/status", Notif: true, Params: &params})
	if text, err := s.Query(ctx, executionipc.LSPWorkspaceSymbols, []string{path, "Example", "50"}); text != "" || err == nil || err.Error() != "LSP project import failed" {
		t.Fatalf("project import query = %q %v", text, err)
	}
	if text, err := s.Query(ctx, executionipc.LSPWorkspaceSymbols, []string{other, "Example", "50"}); err != nil || text != "No symbols found" {
		t.Fatalf("independent empty query = %q %v", text, err)
	}
	if processes.starts != 2 {
		t.Fatalf("symbol queries did not reuse the two project servers: starts=%d", processes.starts)
	}
	result.lease.Release()
	another.Release()
	info, changed, err := s.Uninstall(ctx, "jdtls")
	if err != nil || !changed || info.Status != notInstalled || result.lease.Client.IsAlive() || another.Client.IsAlive() {
		t.Fatalf("uninstall = %+v %t %v", info, changed, err)
	}
}
