package main

import (
	"context"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/localagent"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

// defaultLocalAgentSessions limits concurrent Local sessions when Studio configures no limit.
const defaultLocalAgentSessions = 4

// localAgentPath holds the published Bash login PATH, not candidate settings.
type localAgentPath struct{ path atomic.Pointer[string] }

func (p *localAgentPath) load() string {
	if path := p.path.Load(); path != nil {
		return *path
	}
	return ""
}

func (p *localAgentPath) publish(path string) { p.path.Store(&path) }

func (r productionRuntime) startLocalTurns(ctx context.Context, initial config.DaemonConfig, processes native.Supervisor, temporaryResources *temp.Manager, sessions *atomic.Int64, loginPath *localAgentPath, sessionEnvironment func() map[string]string) (*localagent.Service, error) {
	if r.executionRegistry == nil || r.executionIPCAddress == "" || !filepath.IsAbs(r.cliExecutable) {
		return nil, nil
	}
	dir := filepath.Join(initial.DistributionDir, "runtime", "localagent")
	bundle := filepath.Join(dir, "bridge.mjs")
	var host localagent.LocalRuntimeHost
	_, err := os.Stat(bundle)
	if err != nil && !os.IsNotExist(err) {
		return nil, err
	}
	if err == nil {
		node := "node"
		if runtime.GOOS == "windows" {
			node += ".exe"
		}
		for _, path := range []string{filepath.Join(initial.DistributionDir, "runtime", "code-server", "lib", node), filepath.Join(dir, node)} {
			if nodeSupportsBridge(ctx, path) {
				bridge, err := localagent.New(processes, path, bundle, filepath.Dir(r.cliExecutable), loginPath.load)
				if err != nil {
					return nil, err
				}
				bridge.SessionEnvironment = sessionEnvironment
				host = bridge
				break
			}
		}
		if host == nil {
			slog.Warn("LocalAgent bridge unavailable: distribution does not contain Node 24 or newer")
		}
	}
	return localagent.NewService(ctx, host, filepath.Join(initial.DataDir, "local-turns"), r.executionIPCAddress, r.executionRegistry, temporaryResources, func() int {
		return int(sessions.Load())
	})
}

func nodeSupportsBridge(ctx context.Context, path string) bool {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, path, "--version").Output()
	if err != nil {
		return false
	}
	major, _, found := strings.Cut(strings.TrimPrefix(strings.TrimSpace(string(out)), "v"), ".")
	version, err := strconv.Atoi(major)
	return found && err == nil && version >= 24
}
