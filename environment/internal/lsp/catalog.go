package lsp

import (
	"context"
	"errors"
	"fmt"
	"maps"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// LocalOptions is supplied by the daemon, not by an execution request. DataDir
// already exists, and its LSP store and trusted tool locations must not be
// workspace-writable. Environment is the trusted launch environment.
// HTTPClient carries the daemon's network/proxy policy. A nil client disables downloads.
type LocalOptions struct {
	LoginUnavailable bool
	DataDir          string
	HTTPClient       *http.Client
	Environment      []string
	TrustedTools     map[string]string        // runtime name -> trusted absolute executable
	System           map[string]SystemVersion // service ID -> approved local installation
}

// SystemVersion identifies a daemon-approved, compatible system entry. Discovery
// never executes version probes and never searches the project's PATH. Path
// must be canonical (not a symlink) and the approval must cover its runtime and
// companion files, if any.
type SystemVersion struct{ Path, Version, SHA256 string }

// ServerInfo contains only information safe to expose to an execution caller.
type ServerInfo struct {
	ID                              string
	Extensions                      []string
	Source, Status, Reason, Version string
}

type asset struct {
	Version, URL, SHA256, Format, Entry, Runtime string
	TSServerPath                                 string // archive-relative SDK used by the TypeScript release
	Args                                         []string
}
type catalogEntry struct {
	server   ServerConfig
	assets   map[platform]asset // only verified platform assets
	requires []string
}

type platform struct{ os, arch string }

var currentPlatform = platform{runtime.GOOS, runtime.GOARCH}

func localManifest() []catalogEntry {
	entries := []catalogEntry{
		{server: ServerConfig{ID: "clangd", Command: []string{"clangd"}, Extensions: []string{".c", ".cc", ".cpp", ".cxx", ".h", ".hh", ".hpp", ".hxx"}, FirstMatchMarkers: []string{"compile_commands.json", "compile_flags.txt", ".clangd", ".git"}}},
		{server: ServerConfig{ID: "gopls", Command: []string{"gopls"}, Extensions: []string{".go"}, RootMarkers: []string{"go.work"}, FirstMatchMarkers: []string{"go.mod", ".git"}, Env: map[string]string{"GOTOOLCHAIN": "local", "GOTELEMETRY": "off"}}, requires: []string{"go"}},
		{server: ServerConfig{ID: "jdtls", Command: []string{"jdtls"}, Extensions: []string{".java"}, RootMarkers: []string{"settings.gradle", "settings.gradle.kts", ".mvn"}, FirstMatchMarkers: []string{"pom.xml", "build.gradle", "build.gradle.kts", ".project", ".git"}}},
		{server: ServerConfig{ID: "pyright", Command: []string{"pyright-langserver", "--stdio"}, Extensions: []string{".py", ".pyi"}, FirstMatchMarkers: []string{"pyrightconfig.json", "pyproject.toml", ".git"}}},
		{server: ServerConfig{ID: "rust-analyzer", Command: []string{"rust-analyzer"}, Extensions: []string{".rs"}, FirstMatchMarkers: []string{"Cargo.toml", "rust-project.json", ".git"}, Env: map[string]string{"CARGO_NET_OFFLINE": "true"}}, requires: []string{"cargo", "rustc"}},
		{server: ServerConfig{ID: "typescript-language-server", Command: []string{"typescript-language-server", "--stdio"}, Extensions: []string{".ts", ".tsx", ".js", ".jsx", ".mts", ".cts", ".mjs", ".cjs"}, FirstMatchMarkers: []string{"tsconfig.json", "jsconfig.json", "package.json", ".git"}}},
	}
	for i := range entries {
		entries[i].assets = releaseAssets(entries[i].server.ID)
	}
	return entries
}

type localCatalog struct {
	root    string
	client  *http.Client
	entries map[string]*localEntry
}
type localEntry struct {
	catalogEntry
	asset     asset
	resolver  *ExecutableResolver
	system    SystemVersion
	tools     map[string]string
	operation chan struct{} // serializes install/uninstall for this ID
	query     sync.RWMutex  // prevents lookup/boot from racing with uninstall
}

// NewLocalService creates the single catalog and pool for a daemon's DataDir.
// Keep exactly one live instance per DataDir. Close it on daemon shutdown.
func NewLocalService(options LocalOptions, processes native.Supervisor, pool PoolOptions) (*Service, error) {
	return newLocalService(options, processes, pool, localManifest())
}

func newLocalService(options LocalOptions, processes native.Supervisor, pool PoolOptions, manifest []catalogEntry) (*Service, error) {
	options.System = maps.Clone(options.System)
	options.TrustedTools = maps.Clone(options.TrustedTools)
	session, err := newLocalSession(options, processes, pool, manifest)
	if err != nil {
		return nil, err
	}
	session.disabled = options.LoginUnavailable
	options.Environment = nil
	lifetime, stop := context.WithCancel(context.Background())
	return &Service{current: newGeneration(session), local: options, processes: processes, options: pool, manifest: manifest, lifetime: lifetime, stop: stop}, nil
}
func newLocalSession(options LocalOptions, processes native.Supervisor, pool PoolOptions, manifest []catalogEntry) (*session, error) {
	if !filepath.IsAbs(options.DataDir) {
		return nil, errors.New("LSP DataDir must be absolute")
	}
	catalog := &localCatalog{root: filepath.Join(options.DataDir, "lsp"), client: options.HTTPClient, entries: make(map[string]*localEntry)}
	resolverOptions := ResolverOptionsForEnvironment(options.Environment)
	var servers []ServerConfig
	for _, item := range manifest {
		id := item.server.ID
		selected := item.assets[currentPlatform]
		if !validID(id) || catalog.entries[id] != nil || selected.Version != "" && !selected.valid() {
			return nil, errors.New("invalid local LSP manifest")
		}
		system := options.System[id]
		if system != (SystemVersion{}) && (!filepath.IsAbs(system.Path) || system.Version == "" || !validDigest(system.SHA256)) {
			return nil, fmt.Errorf("invalid system approval for LSP server %q", id)
		}
		item.server = cloneServer(item.server)
		entry := &localEntry{catalogEntry: item, asset: selected, system: system, tools: make(map[string]string), operation: make(chan struct{}, 1)}
		for _, tool := range append(slices.Clone(item.requires), selected.Runtime) {
			if path := options.TrustedTools[tool]; tool != "" && filepath.IsAbs(path) {
				entry.tools[tool] = path
			}
		}
		if len(item.requires) != 0 {
			var paths []string
			for _, tool := range item.requires {
				if path := entry.tools[tool]; path != "" {
					paths = append(paths, filepath.Dir(path))
				}
			}
			if resolverOptions.Path != "" {
				paths = append(paths, resolverOptions.Path)
			}
			if entry.server.Env == nil {
				entry.server.Env = make(map[string]string)
			}
			entry.server.Env["PATH"] = strings.Join(paths, string(os.PathListSeparator))
			entry.resolver = NewExecutableResolver(ResolverOptionsWithEnvironment(resolverOptions, entry.server.Env))
		}
		entry.operation <- struct{}{}
		catalog.entries[id] = entry
		servers = append(servers, entry.server)
	}
	d, err := NewDiscoveryFromServers(servers, resolverOptions)
	if err != nil {
		return nil, err
	}
	d.environment = slices.Clone(options.Environment)
	d.local = catalog
	return newSession(d, processes, pool), nil
}

func validID(id string) bool {
	if id == "" {
		return false
	}
	for _, c := range id {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
			return false
		}
	}
	return true
}

func (e *localEntry) lock(ctx context.Context) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-e.operation:
		if err := ctx.Err(); err != nil {
			e.unlock()
			return err
		}
		return nil
	}
}
func (e *localEntry) unlock() { e.operation <- struct{}{} }

func (s *session) lookup(id string) (*localCatalog, *localEntry, error) {
	catalog := s.Discovery.local
	if catalog == nil || catalog.entries[id] == nil {
		return nil, nil, errors.New("unknown local LSP server")
	}
	return catalog, catalog.entries[id], nil
}

// StatusForPath uses the same selection and availability checks as Lease.
// The boolean is false for a file type outside the local manifest.
func (s *Service) StatusForPath(ctx context.Context, path string) (ServerInfo, bool, error) {
	ctx, finish := s.operationContext(ctx)
	defer finish()
	if err := ctx.Err(); err != nil {
		return ServerInfo{}, false, err
	}
	session, release := s.currentService()
	defer release()
	if session == nil {
		return ServerInfo{}, false, errors.New("LSP closed")
	}
	if c := session.Discovery.local; c != nil {
		if server, ok := session.Discovery.Server(path); ok {
			info, _ := c.resolve(ctx, c.entries[server.ID])
			return info, true, ctx.Err()
		}
	}
	return ServerInfo{}, false, nil
}

// List returns the local inventory in ID order; it neither launches nor downloads.
func (s *Service) List(ctx context.Context) ([]ServerInfo, error) {
	ctx, finish := s.operationContext(ctx)
	defer finish()
	items := []ServerInfo{}
	session, release := s.currentService()
	defer release()
	if session == nil {
		return nil, errors.New("LSP closed")
	}
	if c := session.Discovery.local; c != nil {
		for _, id := range slices.Sorted(maps.Keys(c.entries)) {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			e := c.entries[id]
			info, _ := c.resolve(ctx, e)
			items = append(items, info)
		}
	}
	return items, ctx.Err()
}
