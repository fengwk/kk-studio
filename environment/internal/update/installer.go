package update

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf16"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	maxInstallerBytes = 1 << 20
	jobReadyTimeout   = 15 * time.Second
	installerTimeout  = 60 * time.Second
	// The job starts the installer only after the daemon has queued its PREPARED receipt.
	permitTimeoutSeconds = 120
)

var (
	errInstallerCleanup = errors.New("installer preparation cleanup failed")
)

// JobLauncher registers an operating-system job that outlives the daemon service process.
type JobLauncher func(context.Context, string, []string) error

// InstallerRunnerOptions provides host facts and narrow side-effect boundaries for the managed updater.
type InstallerRunnerOptions struct {
	Platform     string
	Architecture string
	Home         string
	TempDir      string
	Environment  map[string]string
	HTTPClient   *http.Client
	Launch       JobLauncher
	Log          func(string)
}

// InstallerRunner downloads the pinned upstream installer and hands it to a separate user-owned OS job.
type InstallerRunner struct {
	options InstallerRunnerOptions
}

// NewInstallerRunner creates a runner using the current host and standard library process/network facilities.
func NewInstallerRunner(options InstallerRunnerOptions) *InstallerRunner {
	if options.Platform == "" {
		options.Platform = runtime.GOOS
	}
	if options.Architecture == "" {
		options.Architecture = runtime.GOARCH
	}
	if options.Home == "" {
		options.Home, _ = os.UserHomeDir()
	}
	if options.TempDir == "" {
		options.TempDir = os.TempDir()
	}
	if options.Environment == nil {
		options.Environment = environmentMap(os.Environ())
	}
	if options.HTTPClient == nil {
		options.HTTPClient = http.DefaultClient
	}
	if options.Launch == nil {
		options.Launch = launchJob
	}
	return &InstallerRunner{options: options}
}

func (r *InstallerRunner) Configured() bool {
	return r != nil && r.options.Home != "" && r.options.TempDir != "" && r.options.Launch != nil
}

// HandleUpdate prepares an independently running official installer and reports only safe fixed diagnostics.
func (r *InstallerRunner) HandleUpdate(ctx context.Context, command Command, daemonConfig config.DaemonConfig, report func(Progress)) (Outcome, error) {
	outcome, err := r.prepare(ctx, command, daemonConfig, report)
	if err == nil {
		return outcome, nil
	}
	message := "official installer preparation failed; check daemon logs and network"
	if errors.Is(err, errInstallerCleanup) {
		message = "official installer preparation and cleanup failed; check local files"
	}
	if r.options.Log != nil {
		r.options.Log(message)
	}
	return Outcome{Phase: PhaseFailed, Message: message}, nil
}

func (r *InstallerRunner) prepare(ctx context.Context, command Command, daemonConfig config.DaemonConfig, report func(Progress)) (outcome Outcome, resultErr error) {
	if err := ValidateCommand(command); err != nil {
		return Outcome{}, err
	}
	if !uuid.Canonical(daemonConfig.DeploymentID) || daemonConfig.EnvironmentID <= 0 {
		return Outcome{}, errors.New("the daemon configuration has no canonical environment identity")
	}
	if _, err := config.ReleaseKey(r.options.Platform, r.options.Architecture); err != nil {
		return Outcome{}, err
	}
	installerConfig := InstallerConfig{
		Selector:        daemonConfig.Selector(),
		ProxyURL:        daemonConfig.ProxyURL,
		DataDir:         daemonConfig.DataDir,
		DistributionDir: daemonConfig.DistributionDir,
	}
	if err := requireManagedInstallation(installerConfig, r.options.Home, r.options.Platform); err != nil {
		return Outcome{}, err
	}
	if ManagedPending(installerConfig.DataDir) {
		return Outcome{Phase: PhaseFailed, Message: "managed update recovery or observation is in progress"}, nil
	}
	if err := pruneJobFailureFiles(installerConfig.DataDir, maxRetainedJobFailures); err != nil && r.options.Log != nil {
		r.options.Log("stale outer update job diagnostics could not be fully pruned")
	}
	work, cleanupWork, err := prepareJobDirectory(r.options.TempDir, jobPrefix(installerConfig.Selector, installerConfig.DataDir))
	if err != nil {
		return Outcome{}, err
	}
	jobRegistered := false
	defer func() {
		if !jobRegistered {
			cleanupWork(&resultErr)
		}
	}()
	environmentRoot := installerConfig.DataDir
	installer := filepath.Join(work, installerFileName(r.options.Platform))
	if err := r.downloadInstaller(ctx, installerURL(r.options.Platform, command.TargetVersion), installer, daemonConfig.ProxyURL, report); err != nil {
		return Outcome{}, err
	}
	unit := "kk-cli-update-" + command.OperationID
	launchCtx, cancel := context.WithTimeout(ctx, jobReadyTimeout)
	defer cancel()
	if err := r.launchJob(launchCtx, jobFiles{
		work:            work,
		installer:       installer,
		environmentRoot: environmentRoot,
		unit:            unit,
	}, installerConfig, command); err != nil {
		return Outcome{}, err
	}
	jobRegistered = true
	if err := waitForReady(launchCtx, filepath.Join(work, "ready")); err != nil {
		return Outcome{}, errors.New("operating-system update job did not become ready")
	}
	return preparedOutcome(work, environmentRoot, command), nil
}

// launchJob registers the OS job that runs the downloaded installer after the daemon releases the
// update permit.
func (r *InstallerRunner) launchJob(ctx context.Context, files jobFiles, installerConfig InstallerConfig, command Command) error {
	if r.options.Platform == "windows" {
		action := windowsActionScript(files.work, files.installer, files.environmentRoot, installerConfig, command.TargetVersion, command.OperationID, files.unit)
		registration := windowsRegistrationScript(action, files.unit)
		if err := r.options.Launch(ctx, "powershell.exe", []string{"-NoProfile", "-NonInteractive", "-EncodedCommand", encodePowerShell(registration)}); err != nil {
			return errors.New("operating-system update job could not be started")
		}
		return nil
	}
	runnerPath := filepath.Join(files.work, "run.sh")
	if err := native.WritePrivateFile(runnerPath, []byte(unixRunner)); err != nil {
		return errors.New("cannot prepare private update job")
	}
	invocation := unixInvocation(files.work, files.installer, files.environmentRoot, installerConfig, command.TargetVersion, command.OperationID, r.options.Home, r.options.Environment)
	executable, args := unixJobCommand(files.unit, invocation, r.options.Platform)
	if err := r.options.Launch(ctx, executable, args); err != nil {
		return errors.New("operating-system update job could not be started")
	}
	return nil
}

// jobFiles names the private files one update job operates on.
type jobFiles struct {
	work            string
	installer       string
	environmentRoot string
	unit            string
}

func installerFileName(platform string) string {
	if platform == "windows" {
		return "install.ps1"
	}
	return "install.sh"
}

// prepareJobDirectory creates the private directory the installer job writes its progress into and
// reports the failure if it cannot be removed again.
func prepareJobDirectory(tempDir, prefix string) (string, func(*error), error) {
	work, err := os.MkdirTemp(tempDir, prefix)
	if err != nil {
		return "", nil, errors.New("cannot create private update job directory")
	}
	if err = native.EnsurePrivateDirectory(work); err != nil {
		if cleanupErr := os.RemoveAll(work); cleanupErr != nil {
			return "", nil, errors.Join(errors.New("cannot protect update job directory"), errInstallerCleanup, cleanupErr)
		}
		return "", nil, errors.New("cannot protect update job directory")
	}
	return work, func(resultErr *error) {
		if cleanupErr := os.RemoveAll(work); cleanupErr != nil {
			*resultErr = errors.Join(*resultErr, errInstallerCleanup, cleanupErr)
		}
	}, nil
}

// unixJobCommand selects the user-scoped unit runner for the platform.
func unixJobCommand(unit string, invocation []string, platform string) (string, []string) {
	if platform == "darwin" {
		return "launchctl", append([]string{"submit", "-l", unit, "--"}, invocation...)
	}
	return "systemd-run", append([]string{"--user", "--collect", "--unit=" + unit}, invocation...)
}

// preparedOutcome reports the started job, releasing the update permit at most once.
func preparedOutcome(work, environmentRoot string, command Command) Outcome {
	var permitMu sync.Mutex
	permitReleased := false
	lastOperation := filepath.Join(environmentRoot, "last-operation.json")
	return Outcome{
		Phase: PhasePrepared,
		ReleasePermit: func() error {
			permitMu.Lock()
			defer permitMu.Unlock()
			if permitReleased {
				return nil
			}
			if err := requireRegularFile(filepath.Join(work, "ready")); err != nil {
				return errors.New("update job is no longer ready")
			}
			if err := native.WritePrivateFile(filepath.Join(work, "permit"), nil); err != nil {
				return errors.New("update job permit could not be released")
			}
			permitReleased = true
			return nil
		},
		WatchFailure: func(reportFailure func(string)) func() {
			return watchFailure(lastOperation, command.OperationID, reportFailure)
		},
	}
}

func managedEnvironmentRoot(home, selector string) string {
	return filepath.Join(home, ".kk-studio", "environments", selector)
}

func requireManagedInstallation(value InstallerConfig, home, platform string) error {
	if !filepath.IsAbs(home) {
		return errors.New("online update requires the official managed installation")
	}
	root := managedEnvironmentRoot(home, value.Selector)
	if !equalPath(platform, value.DataDir, root) ||
		!equalPath(platform, value.DistributionDir, filepath.Join(root, "lib")) {
		return errors.New("online update requires the official managed installation")
	}
	return nil
}

func equalPath(platform, left, right string) bool {
	if left == "" || right == "" {
		return false
	}
	leftAbs, err := filepath.Abs(left)
	if err != nil {
		return false
	}
	rightAbs, err := filepath.Abs(right)
	if err != nil {
		return false
	}
	leftAbs, rightAbs = filepath.Clean(leftAbs), filepath.Clean(rightAbs)
	if platform == "windows" {
		return strings.EqualFold(leftAbs, rightAbs)
	}
	return leftAbs == rightAbs
}

func installerURL(platform, version string) string {
	script := "install.sh"
	if platform == "windows" {
		script = "install.ps1"
	}
	return "https://raw.githubusercontent.com/fengwk/kk-studio/v" + version + "/scripts/daemon/" + script
}

func clientForProxy(client *http.Client, proxyURL *string) (*http.Client, error) {
	if client == nil {
		return nil, errors.New("HTTP client is not configured")
	}
	configured := *client
	transport, ok := client.Transport.(*http.Transport)
	if client.Transport == nil {
		transport, ok = http.DefaultTransport.(*http.Transport)
	}
	if !ok {
		if proxyURL != nil {
			return nil, errors.New("configured proxy requires an HTTP transport")
		}
		return &configured, nil
	}
	transportCopy := transport.Clone()
	transportCopy.Proxy = nil
	if proxyURL != nil {
		proxy, err := standardProxyURL(*proxyURL)
		if err != nil {
			return nil, err
		}
		transportCopy.Proxy = http.ProxyURL(proxy)
	}
	configured.Transport = transportCopy
	return &configured, nil
}

// standardProxyURL accepts only a plain http proxy endpoint, the shape the official installer
// receives through its environment.
func standardProxyURL(value string) (*url.URL, error) {
	proxy, err := url.Parse(value)
	if err != nil {
		return nil, errors.New("invalid platform proxy")
	}
	port, portErr := strconv.Atoi(proxy.Port())
	if proxy.Scheme != "http" || proxy.Host == "" || proxy.Hostname() == "" || portErr != nil || port < 1 || port > 65535 || proxy.User != nil || proxy.Path != "" || proxy.RawQuery != "" || proxy.ForceQuery || proxy.Fragment != "" || proxy.RawFragment != "" || proxy.Opaque != "" || strings.ContainsAny(value, "?#") {
		return nil, errors.New("invalid platform proxy")
	}
	return proxy, nil
}

func (r *InstallerRunner) downloadInstaller(ctx context.Context, source, destination string, proxyURL *string, report func(Progress)) error {
	downloadCtx, cancel := context.WithTimeout(ctx, installerTimeout)
	defer cancel()
	request, err := http.NewRequestWithContext(downloadCtx, http.MethodGet, source, nil)
	if err != nil {
		return errors.New("official installer download failed")
	}
	clientValue, err := clientForProxy(r.options.HTTPClient, proxyURL)
	if err != nil {
		return errors.New("official installer download failed")
	}
	clientValue.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	response, err := clientValue.Do(request)
	if err != nil {
		return errors.New("official installer download failed")
	}
	defer clientValue.CloseIdleConnections()
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return errors.New("official installer download failed")
	}
	var total *int64
	if response.ContentLength >= 0 {
		value := response.ContentLength
		total = &value
	}
	var body bytes.Buffer
	buffer := make([]byte, 32*1024)
	for {
		count, readErr := response.Body.Read(buffer)
		if count > 0 {
			if body.Len()+count > maxInstallerBytes {
				return errors.New("official installer exceeds size limit")
			}
			_, _ = body.Write(buffer[:count])
			if report != nil {
				report(Progress{DownloadedBytes: int64(body.Len()), TotalBytes: total})
			}
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			return errors.New("official installer download failed")
		}
	}
	if body.Len() == 0 {
		return errors.New("official installer is empty")
	}
	if err := native.WritePrivateFile(destination, body.Bytes()); err != nil {
		return errors.New("official installer could not be stored privately")
	}
	return nil
}

func requireRegularFile(path string) error {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 {
		return errors.New("file is not regular")
	}
	return nil
}

func waitForReady(ctx context.Context, path string) error {
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()
	for {
		if err := requireRegularFile(path); err == nil {
			return nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}

func readBoundedFile(path string, limit int64) ([]byte, error) {
	pathInfo, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !pathInfo.Mode().IsRegular() || pathInfo.Mode()&os.ModeSymlink != 0 {
		return nil, errors.New("diagnostic is not a regular file")
	}
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	fileInfo, err := file.Stat()
	if err != nil || !fileInfo.Mode().IsRegular() || !os.SameFile(pathInfo, fileInfo) {
		return nil, errors.New("diagnostic is not a regular file")
	}
	if limit < 0 || fileInfo.Size() > limit {
		return nil, errors.New("diagnostic exceeds size limit")
	}
	return io.ReadAll(io.LimitReader(file, limit))
}

func jobFailureName(operationID string) string {
	return ".update-job-" + operationID + ".json"
}

const maxRetainedJobFailures = 8

// mktemp's eight random characters or PowerShell's Guid.ToString("N").
var jobFailureTempSuffix = regexp.MustCompile(`^\.tmp\.([a-zA-Z0-9]{8}|[0-9a-f]{32})$`)

// pruneJobFailureFiles bounds retained outer failure diagnostics and removes temporary files
// left behind by jobs killed between creation and rename. Only regular files with canonical
// operation IDs are touched.
func pruneJobFailureFiles(environmentRoot string, keep int) error {
	entries, err := os.ReadDir(environmentRoot)
	if err != nil {
		return err
	}
	type candidate struct {
		name    string
		modTime time.Time
	}
	var retained []candidate
	var failures []error
	now := time.Now()
	for _, entry := range entries {
		name := entry.Name()
		if !strings.HasPrefix(name, ".update-job-") {
			continue
		}
		info, infoErr := entry.Info()
		if infoErr != nil {
			failures = append(failures, infoErr)
			continue
		}
		if !info.Mode().IsRegular() {
			continue
		}
		id, suffix, found := strings.Cut(strings.TrimPrefix(name, ".update-job-"), ".json")
		if !found || !uuid.Canonical(id) {
			continue
		}
		if suffix == "" {
			retained = append(retained, candidate{name: name, modTime: info.ModTime()})
		} else if jobFailureTempSuffix.MatchString(suffix) && now.Sub(info.ModTime()) > 24*time.Hour {
			if removeErr := os.Remove(filepath.Join(environmentRoot, name)); removeErr != nil {
				failures = append(failures, removeErr)
			}
		}
	}
	sort.Slice(retained, func(i, j int) bool {
		if !retained[i].modTime.Equal(retained[j].modTime) {
			return retained[i].modTime.After(retained[j].modTime)
		}
		return retained[i].name < retained[j].name
	})
	if keep < 0 {
		keep = 0
	}
	for _, old := range retained[min(keep, len(retained)):] {
		if removeErr := os.Remove(filepath.Join(environmentRoot, old.name)); removeErr != nil {
			failures = append(failures, removeErr)
		}
	}
	return errors.Join(failures...)
}

func watchFailure(path, operationID string, report func(string)) func() {
	jobPath := filepath.Join(filepath.Dir(path), jobFailureName(operationID))
	stop := make(chan struct{})
	done := make(chan struct{})
	var once sync.Once
	go func() {
		defer close(done)
		ticker := time.NewTicker(time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-stop:
				return
			case <-ticker.C:
				// Only the lock owner publishes last-operation.json. Its matching
				// terminal result takes precedence over the outer job's diagnosis.
				job, failed := readManagedResult(jobPath)
				record, ok := readManagedResult(path)
				if ok && record.OperationID == operationID && (record.Result == "failed" || record.Result == "succeeded") {
					if record.Result == "failed" && report != nil {
						report("official installer failed; check local last-operation.json")
					}
					return
				}
				if failed && job.OperationID == operationID && job.Result == "failed" && job.Phase == "job" {
					if report != nil {
						report("update job failed; check local " + filepath.Base(jobPath))
					}
					return
				}
			}
		}
	}()
	return func() {
		once.Do(func() { close(stop) })
		<-done
	}
}

func unixInvocation(work, installer, environmentRoot string, value InstallerConfig, targetVersion, operationID, home string, environment map[string]string) []string {
	proxy := ""
	if value.ProxyURL != nil {
		proxy = *value.ProxyURL
	}
	path := environment["PATH"]
	if path == "" {
		path = "/usr/bin:/bin"
	}
	args := []string{"env", "-i", "HOME=" + home, "PATH=" + path,
		"https_proxy=" + proxy, "HTTPS_PROXY=" + proxy, "http_proxy=" + proxy, "HTTP_PROXY=" + proxy,
		"no_proxy=", "NO_PROXY=", "KK_STUDIO_UPDATE_OPERATION_ID=" + operationID}
	for _, name := range []string{"XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS"} {
		if environment[name] != "" {
			args = append(args, name+"="+environment[name])
		}
	}
	return append(args, "bash", filepath.Join(work, "run.sh"), work, installer, environmentRoot, operationID, targetVersion, strconv.Itoa(permitTimeoutSeconds), "update", "--env", value.Selector, "--version", targetVersion)
}

const unixRunner = `#!/bin/bash
set -eu
work=$1; installer=$2; envRoot=$3; operationId=$4; targetVersion=$5; permitSeconds=$6
shift 6
record_failure() {
  [[ "$operationId" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]] || return 0
  [[ "$targetVersion" =~ ^[0-9A-Za-z._+-]{1,64}$ ]] || return 0
  [ -d "$envRoot" ] || return 0
  [ ! -L "$envRoot" ] || return 0
  txn="$envRoot/.work/managed-transaction"
  if [ -e "$txn" ] || [ -L "$txn" ]; then
    [ ! -L "$envRoot/.work" ] && [ -f "$txn" ] && [ ! -L "$txn" ] || return 0
    # Retained terminal history must not suppress a subsequent job's result.
    body=$(head -c 385 "$txn") || return 0
    [[ ${#body} -lt 384 && "$body" =~ ^1\|(abandoned|committed|rolled-back)\|([0-9A-Za-z._+-]{1,64})\|([0-9A-Za-z._+-]{1,64})\|[0-9]+\|[A-Za-z0-9-]+\|([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\|[0-9]+$ ]] || return 0
    [ "${BASH_REMATCH[4]}" != "$operationId" ] || return 0
    if [ "${BASH_REMATCH[1]}" = rolled-back ]; then
      # The rollback phase alone does not establish a terminal observation.
      suffix="target=${BASH_REMATCH[2]} previous=${BASH_REMATCH[3]} operationId=${BASH_REMATCH[4]}"
      result="$envRoot/.work/managed-transaction-result"
      [ -f "$result" ] && [ ! -L "$result" ] || return 0
      body=$(head -c 385 "$result") || return 0
      [[ "$body" = "failed rollback online=true $suffix" || "$body" = "failed rollback online=false $suffix" ]] || return 0
    fi
  fi
  current="$envRoot/last-operation.json"
  if [ -f "$current" ] && grep -Fq '"operationId":"'"$operationId"'"' "$current" 2>/dev/null; then return 0; fi
  time=$(( $(date +%s) * 1000 ))
  json=$(printf '{"operationId":"%s","type":"update","targetVersion":"%s","phase":"job","result":"failed","time":%s,"errorCode":"installer"}' "$operationId" "$targetVersion" "$time")
  (( ${#json} <= 4096 )) || return 0
  result="$envRoot/.update-job-$operationId.json"
  tmp=$(mktemp "$result.tmp.XXXXXXXX") || return 1
  if ! printf '%s\n' "$json" >"$tmp" 2>/dev/null || ! chmod 0600 "$tmp" 2>/dev/null || ! mv -f "$tmp" "$result" 2>/dev/null; then
    rm -f "$tmp" 2>/dev/null
    echo 'update job: could not record the installer failure' >&2
    return 1
  fi
}
cleanup() {
  code=$?
  trap - EXIT INT TERM
  if ! rm -rf -- "$work"; then echo 'update job: could not remove the update job directory' >&2; [ "$code" -ne 0 ] || code=1; fi
  exit "$code"
}
trap cleanup EXIT INT TERM
printf '%s\n' "$$" > "$work/ready"
i=0
until [ -f "$work/permit" ]; do
  if [ "$i" -ge "$permitSeconds" ]; then echo 'update receipt permit timed out' >&2; record_failure || :; exit 1; fi
  sleep 1
  i=$((i + 1))
done
set +e
bash "$installer" "$@"
code=$?
set -e
if [ "$code" -ne 0 ]; then record_failure || :; exit "$code"; fi
`

func psQuote(value string) string { return "'" + strings.ReplaceAll(value, "'", "''") + "'" }

func encodePowerShell(script string) string {
	encoded := utf16.Encode([]rune(script))
	data := make([]byte, len(encoded)*2)
	for index, value := range encoded {
		binary.LittleEndian.PutUint16(data[index*2:], value)
	}
	return base64.StdEncoding.EncodeToString(data)
}

func windowsActionScript(work, installer, environmentRoot string, value InstallerConfig, targetVersion, operationID, unit string) string {
	proxy := ""
	if value.ProxyURL != nil {
		proxy = *value.ProxyURL
	}
	ready, permit := psQuote(filepath.Join(work, "ready")), psQuote(filepath.Join(work, "permit"))
	return fmt.Sprintf(`$ErrorActionPreference = 'Stop'
Get-ChildItem Env: | Where-Object { $_.Name -match '^(http|https|all|no)_proxy$' } | Remove-Item
$env:HTTP_PROXY = %s; $env:HTTPS_PROXY = %s; $env:NO_PROXY = ''; $env:KK_DAEMON_INSTALL_PROXY_ENV = '1'
$env:KK_STUDIO_UPDATE_OPERATION_ID = %s
$failed = $true
try {
  [IO.File]::WriteAllText(%s, [string]$PID)
  $deadline = (Get-Date).AddSeconds(%d)
  while (-not (Test-Path -LiteralPath %s)) { if ((Get-Date) -ge $deadline) { throw 'update receipt permit timed out' }; Start-Sleep -Seconds 1 }
  & powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File %s update -Env %s -Version %s
  if ($LASTEXITCODE -ne 0) { throw 'installer failed' }
  $failed = $false
} finally {
  if ($failed) {
    try {
      $root = %s
      $current = Join-Path $root 'last-operation.json'
      $recorded = $false
      if (Test-Path -LiteralPath $current -PathType Leaf) { try { $old = Get-Content -LiteralPath $current -Raw | ConvertFrom-Json; if ($null -ne $old -and $old.operationId -eq %s) { $recorded = $true } } catch { } }
      if (-not $recorded -and (Test-Path -LiteralPath $root -PathType Container) -and -not (Test-Path -LiteralPath (Join-Path $root '.work/managed-upgrade'))) {
        $json = '{"operationId":"%s","type":"update","targetVersion":"%s","phase":"job","result":"failed","time":' + [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + ',"errorCode":"installer"}'
        $result = Join-Path $root %s
        $tmp = $result + '.tmp.' + [Guid]::NewGuid().ToString('N')
        try {
          [IO.File]::WriteAllText($tmp, $json + [Environment]::NewLine)
          if (Test-Path -LiteralPath $result) { [IO.File]::Replace($tmp, $result, [NullString]::Value) } else { [IO.File]::Move($tmp, $result) }
        } finally { [IO.File]::Delete($tmp) }
      }
    } catch { [Console]::Error.WriteLine('update job: could not record the installer failure') }
  }
  Unregister-ScheduledTask -TaskName %s -Confirm:$false -ErrorAction Continue
  Remove-Item -LiteralPath %s -Recurse -Force -ErrorAction Continue
}`, psQuote(proxy), psQuote(proxy), psQuote(operationID), ready, permitTimeoutSeconds, permit, psQuote(installer), psQuote(value.Selector), psQuote(targetVersion), psQuote(environmentRoot), psQuote(operationID), operationID, targetVersion, psQuote(jobFailureName(operationID)), psQuote(unit), psQuote(work))
}

func windowsRegistrationScript(action, unit string) string {
	encodedAction := encodePowerShell(action)
	return fmt.Sprintf(`$ErrorActionPreference = 'Stop'; $action = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument %s; $principal = New-ScheduledTaskPrincipal -UserId ([Security.Principal.WindowsIdentity]::GetCurrent().User.Value) -LogonType Interactive -RunLevel Limited; Register-ScheduledTask -TaskName %s -Action $action -Principal $principal | Out-Null; try { Start-ScheduledTask -TaskName %s } catch { Unregister-ScheduledTask -TaskName %s -Confirm:$false; throw }`, psQuote("-NoProfile -NonInteractive -EncodedCommand "+encodedAction), psQuote(unit), psQuote(unit), psQuote(unit))
}

func launchJob(ctx context.Context, executable string, args []string) error {
	ctx, cancel := context.WithTimeout(ctx, jobReadyTimeout)
	defer cancel()
	command := exec.CommandContext(ctx, executable, args...)
	command.Stdout = io.Discard
	command.Stderr = io.Discard
	if err := command.Run(); err != nil {
		return errors.New("operating-system update job could not be started")
	}
	return nil
}

func environmentMap(values []string) map[string]string {
	out := make(map[string]string, len(values))
	for _, value := range values {
		name, content, ok := strings.Cut(value, "=")
		if ok {
			out[name] = content
		}
	}
	return out
}

// InstallerConfig is the minimal frozen local context required to verify official update ownership.
type InstallerConfig struct {
	Selector        string
	ProxyURL        *string
	DataDir         string
	DistributionDir string
}
