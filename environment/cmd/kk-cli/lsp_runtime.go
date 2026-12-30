package main

import (
	"context"
	"debug/buildinfo"
	"go/version"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// Runtime approvals come from the distribution and standard SDK locations,
// never a workspace, executable supplied by an IPC caller, or PATH lookup.
func trustedLSPTools(ctx context.Context, distribution string) map[string]string {
	tools := make(map[string]string)
	if path := bundledLSPNode(ctx, distribution); path != "" {
		tools["kk-node"] = path
	}
	goPaths := []string{"/usr/local/go/bin/go", "/usr/local/opt/go/bin/go", "/usr/bin/go"}
	switch runtime.GOOS {
	case "windows":
		goPaths = []string{`C:\Program Files\Go\bin\go`}
	case "darwin":
		goPaths = append(goPaths, "/opt/homebrew/opt/go/bin/go")
	}
	for _, path := range goPaths {
		resolved, err := filepath.EvalSymlinks(path)
		if err != nil {
			continue
		}
		info, err := buildinfo.ReadFile(resolved)
		if err == nil && info.Path == "cmd/go" && version.Compare(info.GoVersion, "go1.26.0") >= 0 {
			tools["go"] = resolved
			break
		}
	}
	return tools
}

func bundledLSPNode(ctx context.Context, distribution string) string {
	if !filepath.IsAbs(distribution) {
		return ""
	}
	root, err := filepath.EvalSymlinks(distribution)
	if err != nil {
		return ""
	}
	name := "node"
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	path, err := filepath.EvalSymlinks(filepath.Join(root, "runtime", "code-server", "lib", name))
	if err != nil {
		return ""
	}
	rel, err := filepath.Rel(root, path)
	if err != nil || !filepath.IsLocal(rel) {
		return ""
	}
	info, err := os.Stat(path)
	if err != nil || !info.Mode().IsRegular() {
		return ""
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, path, "--version")
	cmd.Dir = filepath.Dir(path)
	cmd.Env = append(cmd.Environ(), "NODE_OPTIONS=", "NODE_PATH=")
	out, err := cmd.Output()
	major, _, found := strings.Cut(strings.TrimPrefix(strings.TrimSpace(string(out)), "v"), ".")
	v, parseErr := strconv.Atoi(major)
	if err != nil || !found || parseErr != nil || v < 24 {
		return ""
	}
	return path
}
