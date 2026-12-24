package lsp

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	typescriptLanguageServerVersion = "4.3.4"
	typescriptVersion               = "5.8.3"
	TypeScriptProfileID             = "typescript-language-server-4.3.4_typescript-5.8.3"
	typescriptProfileID             = TypeScriptProfileID
	typescriptStagingPrefix         = ".typescript-staging-"
)

//go:embed typescript/package.json
var typescriptPackageJSON []byte

//go:embed typescript/package-lock.json
var typescriptPackageLock []byte

// TypeScriptLibrary installs one verified Linux/amd64 TS profile into a caller-owned,
// same-user library directory. Installed versions are immutable; sessions remain owned by
// their Environment through the existing Facade and keyed by canonical workspace root.
type TypeScriptLibrary struct {
	Directory string
	NPM       string
	// Environment is the Bash login environment the caller resolved once per configuration
	// preparation. It selects npm and is the base of the isolated npm environment; an empty
	// environment never falls back to the Daemon process environment.
	Environment []string
}

// Install publishes the fixed TypeScript profile without replacing an installed version.
func (l TypeScriptLibrary) Install(ctx context.Context) (installed string, retErr error) {
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if runtime.GOOS != "linux" || runtime.GOARCH != "amd64" {
		return "", errors.New("TypeScript LSP profile is verified only on linux/amd64")
	}
	if !filepath.IsAbs(l.Directory) {
		return "", errors.New("TypeScript LSP library directory must be absolute")
	}
	if l.NPM == "" {
		l.NPM = "npm"
	}
	if err := native.EnsurePrivateDirectory(l.Directory); err != nil {
		return "", fmt.Errorf("TypeScript LSP library directory is unavailable: %w", err)
	}
	root, err := filepath.EvalSymlinks(l.Directory)
	if err != nil {
		return "", fmt.Errorf("TypeScript LSP library directory cannot be canonicalized: %w", err)
	}
	root, err = filepath.Abs(root)
	if err != nil {
		return "", fmt.Errorf("TypeScript LSP library directory cannot be resolved: %w", err)
	}
	lock, err := acquireTypeScriptLibraryLock(ctx, root)
	if err != nil {
		return "", err
	}
	defer func() {
		retErr = errors.Join(retErr, lock.Close())
	}()

	if err := cleanupTypeScriptStaging(root); err != nil {
		return "", fmt.Errorf("leftover TypeScript LSP staging directory cleanup failed: %w", err)
	}

	target := filepath.Join(root, typescriptProfileID)
	if info, err := os.Lstat(target); err == nil {
		if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return "", errors.New("installed TypeScript LSP profile is not a private directory")
		}
		if err := validateTypeScriptInstall(target); err != nil {
			return "", fmt.Errorf("installed TypeScript LSP profile is invalid: %w", err)
		}
		return target, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", errors.New("installed TypeScript LSP profile cannot be inspected")
	}
	npm, ok := NewExecutableResolver(ResolverOptionsForEnvironment(l.Environment)).Resolve(l.NPM)
	if !ok {
		return "", errors.New("TypeScript LSP installation requires npm")
	}
	stage, err := os.MkdirTemp(root, typescriptStagingPrefix)
	if err != nil {
		return "", errors.New("TypeScript LSP staging directory cannot be created")
	}
	defer func() {
		if err := os.RemoveAll(stage); err != nil {
			retErr = errors.Join(retErr, fmt.Errorf("TypeScript LSP staging directory cleanup failed: %w", err))
		}
	}()
	if err := os.WriteFile(filepath.Join(stage, "package.json"), typescriptPackageJSON, 0600); err != nil {
		return "", errors.New("TypeScript LSP package manifest cannot be staged")
	}
	if err := os.WriteFile(filepath.Join(stage, "package-lock.json"), typescriptPackageLock, 0600); err != nil {
		return "", errors.New("TypeScript LSP package lock cannot be staged")
	}
	cacheDir := filepath.Join(stage, ".npm-cache")
	npmHome := filepath.Join(stage, ".npm-home")
	npmConfig := filepath.Join(stage, ".npmrc")
	if err := os.Mkdir(npmHome, 0700); err != nil {
		return "", errors.New("temporary TypeScript LSP npm home cannot be created")
	}
	if err := os.WriteFile(npmConfig, nil, 0600); err != nil {
		return "", errors.New("temporary TypeScript LSP npm configuration cannot be created")
	}
	cmd := exec.CommandContext(ctx, npm, "ci", "--ignore-scripts", "--no-audit", "--no-fund", "--no-progress", "--cache="+cacheDir, "--userconfig="+npmConfig, "--logs-max=0")
	cmd.Dir = stage
	cmd.Env = isolatedNPMEnvironment(l.Environment, stage)
	if err := cmd.Run(); err != nil {
		return "", errors.New("TypeScript LSP dependencies could not be installed from the pinned lockfile")
	}
	if err := os.RemoveAll(cacheDir); err != nil {
		return "", errors.New("temporary TypeScript LSP npm cache could not be removed")
	}
	if err := os.Remove(npmConfig); err != nil {
		return "", errors.New("temporary TypeScript LSP npm configuration could not be removed")
	}
	if err := os.RemoveAll(npmHome); err != nil {
		return "", errors.New("temporary TypeScript LSP npm home could not be removed")
	}
	if err := validateTypeScriptInstall(stage); err != nil {
		return "", fmt.Errorf("TypeScript LSP installation failed validation: %w", err)
	}
	if err := os.Rename(stage, target); err != nil {
		return "", errors.New("TypeScript LSP installation could not be atomically published")
	}
	return target, nil
}

// cleanupTypeScriptStaging removes staging left by an interrupted installation. The caller holds
// the library install lock, so no other installer owns a staging directory.
func cleanupTypeScriptStaging(library string) error {
	root, err := os.OpenRoot(library)
	if err != nil {
		return err
	}
	defer root.Close()
	_, err = native.RemoveLeftoverDirectories(root, typescriptStagingPrefix, nil)
	return err
}

// TypeScriptServerConfig returns the configured-server declaration for an already installed
// profile. The caller adds it to its Environment's LSP declarations; no session is shared.
// The login environment selects and version-checks Node.js.
func TypeScriptServerConfig(libraryDirectory string, environment []string) (config.LSPServerConfig, error) {
	if runtime.GOOS != "linux" || runtime.GOARCH != "amd64" {
		return config.LSPServerConfig{}, errors.New("TypeScript LSP profile is verified only on linux/amd64")
	}
	if !filepath.IsAbs(libraryDirectory) {
		return config.LSPServerConfig{}, errors.New("TypeScript LSP library directory must be absolute")
	}
	target, err := filepath.EvalSymlinks(libraryDirectory)
	if err != nil {
		return config.LSPServerConfig{}, errors.New("TypeScript LSP library directory cannot be resolved")
	}
	profileDir := filepath.Join(target, typescriptProfileID)
	profileInfo, err := os.Lstat(profileDir)
	if err != nil || !profileInfo.IsDir() || profileInfo.Mode()&os.ModeSymlink != 0 {
		return config.LSPServerConfig{}, errors.New("installed TypeScript LSP profile is unavailable")
	}
	if err := validateTypeScriptInstall(profileDir); err != nil {
		return config.LSPServerConfig{}, err
	}
	node, err := verifiedNodeExecutable(environment)
	if err != nil {
		return config.LSPServerConfig{}, err
	}
	cli := filepath.Join(profileDir, "node_modules", "typescript-language-server", "lib", "cli.mjs")
	return config.LSPServerConfig{
		ID:                typescriptProfileID,
		Command:           []string{node, cli, "--stdio"},
		Extensions:        []string{".ts", ".tsx", ".js", ".jsx", ".mts", ".cts", ".mjs", ".cjs"},
		RootMarkers:       []string{"tsconfig.json", "jsconfig.json", "package.json"},
		FirstMatchMarkers: []string{"tsconfig.json", "jsconfig.json", "package.json"},
	}, nil
}

func isolatedNPMEnvironment(environment []string, stage string) []string {
	var env []string
	for _, item := range environment {
		key, _, _ := strings.Cut(item, "=")
		switch strings.ToUpper(key) {
		case "HOME", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "NPM_CONFIG_USERCONFIG":
			continue
		default:
			env = append(env, item)
		}
	}
	return append(env,
		"HOME="+filepath.Join(stage, ".npm-home"),
		"XDG_CONFIG_HOME="+filepath.Join(stage, ".npm-home", ".config"),
		"XDG_CACHE_HOME="+filepath.Join(stage, ".npm-home", ".cache"),
	)
}

func verifiedNodeExecutable(environment []string) (string, error) {
	node, ok := NewExecutableResolver(ResolverOptionsForEnvironment(environment)).Resolve("node")
	if !ok {
		return "", errors.New("TypeScript LSP requires Node.js 18 or later")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	probe := exec.CommandContext(ctx, node, "--version")
	probe.Env = environment
	output, err := probe.Output()
	if err != nil {
		return "", errors.New("TypeScript LSP requires Node.js 18 or later")
	}
	version := strings.TrimPrefix(strings.TrimSpace(string(output)), "v")
	majorText, _, _ := strings.Cut(version, ".")
	major, err := strconv.Atoi(majorText)
	if err != nil || major < 18 {
		return "", errors.New("TypeScript LSP requires Node.js 18 or later")
	}
	return node, nil
}

func validateTypeScriptInstall(directory string) error {
	for _, path := range []string{
		filepath.Join(directory, "node_modules"),
		filepath.Join(directory, "node_modules", "typescript-language-server"),
		filepath.Join(directory, "node_modules", "typescript-language-server", "lib"),
		filepath.Join(directory, "node_modules", "typescript"),
	} {
		info, err := os.Lstat(path)
		if err != nil {
			return err
		}
		if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return errors.New("installed TypeScript LSP package directory is invalid")
		}
	}
	versions := []struct {
		path, version string
	}{
		{filepath.Join(directory, "node_modules", "typescript-language-server", "package.json"), typescriptLanguageServerVersion},
		{filepath.Join(directory, "node_modules", "typescript", "package.json"), typescriptVersion},
	}
	for _, item := range versions {
		info, err := os.Lstat(item.path)
		if err != nil {
			return err
		}
		if !info.Mode().IsRegular() {
			return errors.New("installed TypeScript LSP package metadata is not a regular file")
		}
		data, err := os.ReadFile(item.path)
		if err != nil {
			return err
		}
		var metadata struct {
			Version string `json:"version"`
		}
		if err := json.Unmarshal(data, &metadata); err != nil || metadata.Version != item.version {
			return errors.New("installed TypeScript LSP package version does not match the fixed profile")
		}
	}
	binary := filepath.Join(directory, "node_modules", ".bin", "typescript-language-server")
	info, err := os.Stat(binary)
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Mode().Perm()&0111 == 0 {
		return errors.New("installed TypeScript LSP command is not executable")
	}
	cli := filepath.Join(directory, "node_modules", "typescript-language-server", "lib", "cli.mjs")
	info, err = os.Lstat(cli)
	if err != nil || !info.Mode().IsRegular() {
		return errors.New("installed TypeScript LSP entrypoint is unavailable")
	}
	return nil
}

func acquireTypeScriptLibraryLock(ctx context.Context, directory string) (native.DirectoryLock, error) {
	for {
		lock, err := native.AcquireDirectoryLock(directory, native.InstallLockFileName)
		if err == nil {
			return lock, nil
		}
		if !errors.Is(err, native.ErrDirectoryLockBusy) {
			return nil, fmt.Errorf("TypeScript LSP library lock could not be acquired: %w", err)
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(100 * time.Millisecond):
		}
	}
}
