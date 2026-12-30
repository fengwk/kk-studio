package ide

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	healthRequestTimeout = 2 * time.Second
	loginRequestTimeout  = 5 * time.Second
)

// CodeServerLaunch is the fixed bundled Node executable and entrypoint.
type CodeServerLaunch struct {
	Executable string
	Args       []string
}

// ResolveCodeServerLaunch resolves only the bundled Node distribution; system Node is not used.
func ResolveCodeServerLaunch(distributionDir string) (CodeServerLaunch, error) {
	runtimeDir := filepath.Join(distributionDir, "runtime", "code-server")
	nodeName := "node"
	if runtime.GOOS == "windows" {
		nodeName = "node.exe"
	}
	executable := filepath.Join(runtimeDir, "lib", nodeName)
	entry := filepath.Join(runtimeDir, "out", "node", "entry.js")
	if _, err := os.Stat(executable); err != nil {
		return CodeServerLaunch{}, NewError("code-server runtime is not installed", "UNAVAILABLE")
	}
	if _, err := os.Stat(entry); err != nil {
		return CodeServerLaunch{}, NewError("code-server runtime is not installed", "UNAVAILABLE")
	}
	return CodeServerLaunch{Executable: executable, Args: []string{entry}}, nil
}

type preparedStart struct {
	launch                    CodeServerLaunch
	port                      int
	password, managementToken string
}

func prepareStart(distributionDir string, paths IDEPaths) (*preparedStart, error) {
	launch, err := ResolveCodeServerLaunch(distributionDir)
	if err != nil {
		return nil, err
	}
	for _, dir := range []string{paths.IDEDir, paths.CodeServerDir, paths.UserDataDir, paths.ExtensionsDir, paths.RuntimeDir, paths.ViewsDir} {
		if err := native.EnsurePrivateDirectory(dir); err != nil {
			return nil, NewError("code-server storage is unavailable", "UNAVAILABLE")
		}
	}
	if err := installBridgeExtension(distributionDir, paths.ExtensionsDir); err != nil {
		return nil, err
	}
	port, err := allocateLoopbackPort()
	if err != nil {
		return nil, NewError("code-server port is unavailable", "UNAVAILABLE")
	}
	password, err := randomToken()
	if err != nil {
		return nil, NewError("code-server startup failed", "UNAVAILABLE")
	}
	managementToken, err := randomToken()
	if err != nil {
		return nil, NewError("code-server startup failed", "UNAVAILABLE")
	}
	configData := []byte(fmt.Sprintf("bind-addr: 127.0.0.1:%d\nauth: password\npassword: %s\ncert: false\n", port, password))
	if err := native.WritePrivateFile(paths.ConfigFile, configData); err != nil {
		return nil, NewError("code-server storage is unavailable", "UNAVAILABLE")
	}
	return &preparedStart{launch: launch, port: port, password: password, managementToken: managementToken}, nil
}

func (start *preparedStart) processSpec(paths IDEPaths, bridge BridgeCredentials, ipcDirectory string) native.ProcessSpec {
	args := append([]string(nil), start.launch.Args...)
	if ipcDirectory != "" {
		args = append(args, "--session-socket", filepath.Join(ipcDirectory, sessionSocketName))
	}
	args = append(args, "--config", paths.ConfigFile, "--bind-addr", fmt.Sprintf("127.0.0.1:%d", start.port), "--auth", "password", "--user-data-dir", paths.UserDataDir, "--extensions-dir", paths.ExtensionsDir, "--disable-proxy", "--disable-telemetry", "--disable-update-check", "--disable-workspace-trust", "--disable-getting-started-override")
	return native.ProcessSpec{
		Executable: start.launch.Executable, Args: args, Directory: paths.CodeServerDir,
		Env: mergeEnvironment(os.Environ(), map[string]string{
			"KK_STUDIO_IDE_BRIDGE_URL":             bridge.URL,
			"KK_STUDIO_IDE_BRIDGE_TOKEN":           bridge.Token,
			"KK_STUDIO_IDE_BRIDGE_DOCUMENTS_TOKEN": bridge.DocumentsToken,
			"KK_STUDIO_IDE_MANAGEMENT_TOKEN":       start.managementToken,
			"KK_STUDIO_CODE_SERVER_DATA_DIR":       paths.RuntimeDir,
		}),
	}
}

func (start *preparedStart) waitForHealth(ctx context.Context, client *http.Client, processExit <-chan struct{}) error {
	ticker := time.NewTicker(50 * time.Millisecond)
	defer ticker.Stop()
	deadline := time.NewTimer(startupTimeout)
	defer deadline.Stop()
	for {
		requestCtx, cancel := context.WithTimeout(ctx, healthRequestTimeout)
		req, err := http.NewRequestWithContext(requestCtx, http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/healthz", start.port), nil)
		if err == nil {
			res, requestErr := client.Do(req)
			if requestErr == nil {
				_ = res.Body.Close()
				if res.StatusCode >= 200 && res.StatusCode < 300 {
					cancel()
					return nil
				}
			}
		}
		cancel()
		select {
		case <-ctx.Done():
			return ErrCancelled
		case <-processExit:
			return NewError("code-server exited during startup", "UNAVAILABLE")
		case <-deadline.C:
			return NewError("code-server did not become ready", "UNAVAILABLE")
		case <-ticker.C:
		}
	}
}

func (start *preparedStart) login(ctx context.Context, client *http.Client) (string, error) {
	requestCtx, cancel := context.WithTimeout(ctx, loginRequestTimeout)
	defer cancel()
	form := url.Values{"password": {start.password}}
	req, err := http.NewRequestWithContext(requestCtx, http.MethodPost, fmt.Sprintf("http://127.0.0.1:%d/login", start.port), strings.NewReader(form.Encode()))
	if err != nil {
		return "", NewError("code-server login failed", "UNAVAILABLE")
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	res, err := client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return "", ErrCancelled
		}
		return "", NewError("code-server login failed", "UNAVAILABLE")
	}
	defer res.Body.Close()
	for _, cookie := range res.Cookies() {
		if cookie.Name == "code-server-session" {
			return cookie.Name + "=" + cookie.Value, nil
		}
	}
	return "", NewError("code-server login failed", "UNAVAILABLE")
}

func allocateLoopbackPort() (int, error) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	port := listener.Addr().(*net.TCPAddr).Port
	if err := listener.Close(); err != nil {
		return 0, err
	}
	return port, nil
}

func randomToken() (string, error) {
	value := make([]byte, 32)
	if _, err := rand.Read(value); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(value), nil
}

func mergeEnvironment(in []string, values map[string]string) []string {
	result := make([]string, 0, len(in)+len(values))
	for _, entry := range in {
		key, _, ok := strings.Cut(entry, "=")
		if _, present := values[key]; ok && !present {
			result = append(result, entry)
		}
	}
	keys := make([]string, 0, len(values))
	for key := range values {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	for _, key := range keys {
		result = append(result, key+"="+values[key])
	}
	return result
}
