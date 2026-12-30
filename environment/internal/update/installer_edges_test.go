package update

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
	"unicode/utf16"
)

// Exercises platform-specific job registration without launching an installer in tests.
func TestInstallerRunnerBuildsDarwinAndWindowsJobs(t *testing.T) {
	for _, platform := range []string{"darwin", "windows"} {
		t.Run(platform, func(t *testing.T) {
			home, _, temp := installerFixture(t)
			var executable string
			var args []string
			runner := NewInstallerRunner(InstallerRunnerOptions{
				Platform: platform, Architecture: "amd64", Home: home, TempDir: temp,
				HTTPClient: &http.Client{Transport: roundTripFunc(func(*http.Request) (*http.Response, error) { return installerResponse(http.StatusOK, "script"), nil })},
				Launch: func(ctx context.Context, file string, arguments []string) error {
					executable, args = file, append([]string(nil), arguments...)
					if err := ctx.Err(); err != nil {
						return err
					}
					entries, err := os.ReadDir(temp)
					if err != nil || len(entries) != 1 {
						return errors.New("update work directory not found")
					}
					return os.WriteFile(filepath.Join(temp, entries[0].Name(), "ready"), nil, 0600)
				},
			})
			outcome, err := runner.prepare(context.Background(), Command{OperationID: installerTestOperationID, TargetVersion: "2.0.0"}, installerConfig(home), nil)
			if err != nil || outcome.Phase != PhasePrepared {
				t.Fatalf("prepared result=%+v err=%v", outcome, err)
			}
			entries, err := os.ReadDir(temp)
			if err != nil || len(entries) != 1 {
				t.Fatalf("job workspace entries=%v err=%v", entries, err)
			}
			work := filepath.Join(temp, entries[0].Name())
			defer os.RemoveAll(work)
			if err := outcome.ReleasePermit(); err != nil {
				t.Fatal(err)
			}
			stop := outcome.WatchFailure(func(string) { t.Fatal("watcher reported a failure without a result") })
			stop()
			if platform == "darwin" {
				if executable != "launchctl" || !containsArg(args, "submit") || !containsArg(args, "-l") {
					t.Fatalf("launchctl handoff executable=%q args=%v", executable, args)
				}
			} else {
				if executable != "powershell.exe" || !containsArg(args, "-EncodedCommand") {
					t.Fatalf("scheduled task handoff executable=%q args=%v", executable, args)
				}
				encoded := args[len(args)-1]
				registrationBytes, err := decodePowerShell(encoded)
				if err != nil || !strings.Contains(decodeUTF16(registrationBytes), "Register-ScheduledTask") || !strings.Contains(decodeUTF16(registrationBytes), "Start-ScheduledTask") {
					t.Fatalf("scheduled task registration script decode failed: %v", err)
				}
			}
		})
	}
}

// Keeps update adapters configured only with usable host boundaries and sanitizes launcher failures.
func TestInstallerRunnerBoundariesAndSafeLauncherErrors(t *testing.T) {
	var nilRunner *InstallerRunner
	if nilRunner.Configured() {
		t.Fatal("nil runner reports configured")
	}
	runner := NewInstallerRunner(InstallerRunnerOptions{Home: t.TempDir(), TempDir: t.TempDir()})
	if !runner.Configured() {
		t.Fatal("default runner boundaries were not configured")
	}

	home, _, temp := installerFixture(t)
	logs := []string{}
	failed := NewInstallerRunner(InstallerRunnerOptions{
		Platform: "linux", Architecture: "amd64", Home: home, TempDir: temp,
		HTTPClient: &http.Client{Transport: roundTripFunc(func(*http.Request) (*http.Response, error) { return installerResponse(http.StatusOK, "script"), nil })},
		Launch:     func(context.Context, string, []string) error { return errors.New("secret launch diagnostic") },
		Log:        func(message string) { logs = append(logs, message) },
	})
	outcome, err := failed.HandleUpdate(context.Background(), Command{OperationID: installerTestOperationID, TargetVersion: "2.0.0"}, installerConfig(home), nil)
	if err != nil || outcome.Phase != PhaseFailed || strings.Contains(outcome.Message, "secret") || len(logs) != 1 || strings.Contains(logs[0], "secret") {
		t.Fatalf("unsafe failure outcome=%+v logs=%v err=%v", outcome, logs, err)
	}
	entries, err := os.ReadDir(temp)
	if err != nil || len(entries) != 0 {
		t.Fatalf("failed launcher left an unregistered workspace: entries=%v err=%v", entries, err)
	}
}

// Verifies timeout, content-size, and non-redirect behavior at the HTTP boundary.
func TestInstallerDownloadContextAndRedirectPolicy(t *testing.T) {
	home, _, temp := installerFixture(t)
	requests := 0
	client := &http.Client{Transport: roundTripFunc(func(request *http.Request) (*http.Response, error) {
		requests++
		if request.URL.Scheme != "https" {
			return nil, errors.New("unexpected scheme")
		}
		response := installerResponse(http.StatusFound, "redirect")
		response.Header.Set("Location", "https://other.example/installer.sh")
		return response, nil
	})}
	runner := NewInstallerRunner(InstallerRunnerOptions{Platform: "linux", Architecture: "amd64", Home: home, TempDir: temp, HTTPClient: client, Launch: func(context.Context, string, []string) error { t.Fatal("redirected script was launched"); return nil }})
	outcome, err := runner.HandleUpdate(context.Background(), Command{OperationID: installerTestOperationID, TargetVersion: "1.0.0"}, installerConfig(home), nil)
	if err != nil || outcome.Phase != PhaseFailed || requests != 1 {
		t.Fatalf("redirect handling outcome=%+v err=%v requests=%d", outcome, err, requests)
	}

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := runner.prepare(ctx, Command{OperationID: installerTestOperationID, TargetVersion: "1.0.0"}, installerConfig(home), nil); err == nil {
		t.Fatal("cancelled preparation succeeded")
	}
	if err := waitForReady(ctx, filepath.Join(temp, "missing-ready")); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled ready wait error = %v", err)
	}
}

// Reads only bounded diagnostics and stops after a matching successful operation.
func TestInstallerDiagnosticReadBoundsAndSuccess(t *testing.T) {
	path := filepath.Join(t.TempDir(), "last-operation.json")
	if _, err := readBoundedFile(path, 4097); err == nil {
		t.Fatal("missing diagnostic file was read")
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := readBoundedFile(path, 4097); err == nil {
		t.Fatal("directory diagnostic was read")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(`{"operationId":"`+installerTestOperationID+`","result":"succeeded"}`), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(path, path+".link"); err == nil {
		if _, err := readBoundedFile(path+".link", 4097); err == nil {
			t.Fatal("symlinked diagnostic was read")
		}
	}
	if err := os.WriteFile(path, []byte(strings.Repeat("x", 4098)), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := readBoundedFile(path, 4097); err == nil {
		t.Fatal("oversized diagnostic was read")
	}
	if err := os.WriteFile(path, []byte(`{"operationId":"`+installerTestOperationID+`","result":"succeeded"}`), 0600); err != nil {
		t.Fatal(err)
	}
	job := filepath.Join(filepath.Dir(path), jobFailureName(installerTestOperationID))
	if err := os.WriteFile(job, []byte(`{"operationId":"`+installerTestOperationID+`","phase":"job","result":"failed"}`), 0600); err != nil {
		t.Fatal(err)
	}
	reported := make(chan string, 1)
	stop := watchFailure(path, installerTestOperationID, func(message string) { reported <- message })
	select {
	case message := <-reported:
		t.Fatalf("successful operation reported failure: %q", message)
	case <-time.After(1100 * time.Millisecond):
	}
	stop()
}

// Checks exact managed paths and Windows case-insensitive path identity.
func TestManagedUpdatePathValidation(t *testing.T) {
	home := t.TempDir()
	value := installerConfig(home)
	if err := requireManagedInstallation(InstallerConfig{Selector: value.Selector(), DataDir: strings.ToUpper(value.DataDir), DistributionDir: strings.ToUpper(value.DistributionDir)}, home, "windows"); err != nil {
		t.Fatalf("Windows case-insensitive card paths = %v", err)
	}
	if err := requireManagedInstallation(InstallerConfig{Selector: value.Selector(), DataDir: value.DataDir, DistributionDir: value.DistributionDir}, "relative-home", "linux"); err == nil {
		t.Fatal("relative home directory was accepted")
	}
	if installerURL("windows", "1.0.0") != "https://raw.githubusercontent.com/fengwk/kk-studio/v1.0.0/scripts/daemon/install.ps1" {
		t.Fatal("Windows installer URL used the wrong script")
	}
	if runtime.GOOS != "windows" {
		if executable, err := exec.LookPath("true"); err == nil {
			if err := launchJob(context.Background(), executable, nil); err != nil {
				t.Fatalf("successful OS launcher result = %v", err)
			}
		}
		if executable, err := exec.LookPath("false"); err == nil {
			if err := launchJob(context.Background(), executable, nil); err == nil {
				t.Fatal("failing OS launcher returned success")
			}
		}
	}
}

// Keeps the packaged Unix runner syntactically valid as a standalone Bash job.
func TestUnixRunnerScriptParses(t *testing.T) {
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("bash is unavailable on this host")
	}
	if output, err := exec.Command(bash, "-n", "-c", unixRunner).CombinedOutput(); err != nil {
		t.Fatalf("Unix update runner did not parse: %v: %s", err, output)
	}
}

func TestUnixRunnerExecutesInstallerRecordsFailureAndCleansWorkspace(t *testing.T) {
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("bash is unavailable on this host")
	}
	root := t.TempDir()
	work := filepath.Join(root, "work")
	if err := os.Mkdir(work, 0700); err != nil {
		t.Fatal(err)
	}
	environmentRoot := filepath.Join(root, "environment")
	if err := os.Mkdir(environmentRoot, 0700); err != nil {
		t.Fatal(err)
	}
	installer := filepath.Join(root, "install.sh")
	if err := os.WriteFile(installer, []byte("exit 23\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(work, "permit"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	operationID := installerTestOperationID
	managedWork := filepath.Join(environmentRoot, ".work")
	if err := os.Mkdir(managedWork, 0700); err != nil {
		t.Fatal(err)
	}
	transaction := filepath.Join(managedWork, "managed-transaction")
	abandoned := "1|abandoned|1.2.0|1.1.1|99999999|test-boot|55555555-5555-4555-8555-555555555555|1234\n"
	if err := os.WriteFile(transaction, []byte(abandoned), 0600); err != nil {
		t.Fatal(err)
	}
	command := exec.Command(bash, "-c", unixRunner, "runner", work, installer, environmentRoot, operationID, "2.0.0", "0", "update", "--env", operationID, "--version", "2.0.0")
	if err := command.Run(); err == nil {
		t.Fatal("failed installer was reported as successful")
	}
	if _, err := os.Stat(work); !os.IsNotExist(err) {
		t.Fatalf("runner workspace remains after installer failure: %v", err)
	}
	if _, err := os.Stat(filepath.Join(environmentRoot, "last-operation.json")); !os.IsNotExist(err) {
		t.Fatalf("outer runner published an official result: %v", err)
	}
	jobPath := filepath.Join(environmentRoot, jobFailureName(operationID))
	if info, err := os.Stat(jobPath); runtime.GOOS != "windows" && (err != nil || info.Mode().Perm() != 0o600) {
		t.Fatalf("fallback failure record mode=%v err=%v", info, err)
	}
	record, err := os.ReadFile(jobPath)
	if err != nil {
		t.Fatal(err)
	}
	for _, expected := range []string{`"operationId":"` + operationID + `"`, `"targetVersion":"2.0.0"`, `"phase":"job"`, `"result":"failed"`} {
		if !strings.Contains(string(record), expected) {
			t.Fatalf("fallback failure record %q lacks %q", record, expected)
		}
	}

	if data, err := os.ReadFile(transaction); err != nil || string(data) != abandoned {
		t.Fatalf("previous transaction was changed: %v", err)
	}
	if err := os.Remove(jobPath); err != nil {
		t.Fatal(err)
	}
	officialRecord := `{"operationId":"` + operationID + `","phase":"installer","result":"failed"}`
	if err := os.WriteFile(filepath.Join(environmentRoot, "last-operation.json"), []byte(officialRecord), 0600); err != nil {
		t.Fatal(err)
	}
	work = filepath.Join(root, "work-existing-record")
	if err := os.Mkdir(work, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(work, "permit"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	command = exec.Command(bash, "-c", unixRunner, "runner", work, installer, environmentRoot, operationID, "2.0.0", "0", "update", "--env", operationID, "--version", "2.0.0")
	if err := command.Run(); err == nil {
		t.Fatal("failed installer was reported as successful with an existing operation record")
	}
	if _, err := os.Stat(jobPath); !os.IsNotExist(err) {
		t.Fatalf("duplicate failure for an official result: %v", err)
	}
	preserved, err := os.ReadFile(filepath.Join(environmentRoot, "last-operation.json"))
	if err != nil || string(preserved) != officialRecord {
		t.Fatalf("official installer record was changed: %q, %v", preserved, err)
	}
	if _, err := os.Stat(work); !os.IsNotExist(err) {
		t.Fatalf("runner workspace remains after fallback was suppressed: %v", err)
	}
}

func TestUnixRunnerDistinguishesTerminalHistoryFromActiveRecovery(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("requires a Unix update runner")
	}
	for _, tc := range []struct {
		name, phase, online string
		sameOperation       bool
		wantFailure         bool
	}{
		{name: "committed", phase: "committed", wantFailure: true},
		{name: "rollback online", phase: "rolled-back", online: "true", wantFailure: true},
		{name: "rollback offline", phase: "rolled-back", online: "false", wantFailure: true},
		{name: "rollback awaiting observation", phase: "rolled-back", online: "pending"},
		{name: "unpublished rollback result", phase: "rolled-back"},
		{name: "active rollback", phase: "rolling-back"},
		{name: "current rollback", phase: "rolled-back", online: "true", sameOperation: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root, work := t.TempDir(), t.TempDir()
			managedWork := filepath.Join(root, ".work")
			if err := os.Mkdir(managedWork, 0700); err != nil {
				t.Fatal(err)
			}
			oldID := "55555555-5555-4555-8555-555555555555"
			id := installerTestOperationID
			if tc.sameOperation {
				oldID = id
			}
			txnPath := filepath.Join(managedWork, "managed-transaction")
			txn := "1|" + tc.phase + "|1.2.0|1.1.1|123|test-boot|" + oldID + "|1234\n"
			if err := os.WriteFile(txnPath, []byte(txn), 0600); err != nil {
				t.Fatal(err)
			}
			if tc.online != "" {
				body := "failed rollback online=" + tc.online + " target=1.2.0 previous=1.1.1 operationId=" + oldID + "\n"
				if err := os.WriteFile(filepath.Join(managedWork, "managed-transaction-result"), []byte(body), 0600); err != nil {
					t.Fatal(err)
				}
			}
			// Fail before the installer starts, so only the outer runner can report the job.
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, "bash", "-c", unixRunner, "runner", work, filepath.Join(work, "install.sh"), root, id, "2.0.0", "0")
			out, err := cmd.CombinedOutput()
			if err == nil || !strings.Contains(string(out), "update receipt permit timed out") {
				t.Fatalf("expected permit timeout, got %v: %s", err, out)
			}
			jobPath := filepath.Join(root, jobFailureName(id))
			if tc.wantFailure {
				record, ok := readManagedResult(jobPath)
				if !ok || record.OperationID != id || record.Target != "2.0.0" || record.Result != "failed" || record.Phase != "job" {
					t.Fatalf("missing current job failure: %+v", record)
				}
			} else if _, err := os.Stat(jobPath); !os.IsNotExist(err) {
				t.Fatalf("runner should defer to current transaction or active recovery: %v", err)
			}
			if body, err := os.ReadFile(txnPath); err != nil || string(body) != txn {
				t.Fatalf("runner changed the transaction: %q, %v", body, err)
			}
		})
	}
}

func TestPruneJobFailureFilesBoundsRetention(t *testing.T) {
	root := t.TempDir()
	const prefix = ".update-job-"
	for i := 0; i < 12; i++ {
		id := fmt.Sprintf("11111111-2222-4333-8444-%012d", i)
		path := filepath.Join(root, jobFailureName(id))
		if err := os.WriteFile(path, []byte(`{"phase":"job"}`), 0o600); err != nil {
			t.Fatal(err)
		}
		stamp := time.Unix(1700000000+int64(i), 0)
		if err := os.Chtimes(path, stamp, stamp); err != nil {
			t.Fatal(err)
		}
	}
	const tmp = prefix + "11111111-2222-4333-8444-000000000001.json.tmp."
	temps := []struct {
		name        string
		old, remove bool
	}{
		{tmp + "aBcD1234", true, true},
		{tmp + "deadbeef", false, false},
		{tmp + "123e4567e89b42d3a456426614174001", true, true},
		{tmp + "123e4567e89b42d3a456426614174002", false, false},
		{prefix + "note.json.tmp.deadbeef", true, false},
		{tmp + "deadbeef.extra", true, false},
		{tmp + "dead-bee", true, false},
		{tmp + "123e4567e89b42d3a45642661417400z", true, false},
	}
	oldStamp := time.Now().Add(-25 * time.Hour)
	for _, tc := range temps {
		path := filepath.Join(root, tc.name)
		if err := os.WriteFile(path, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		if tc.old {
			if err := os.Chtimes(path, oldStamp, oldStamp); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := pruneJobFailureFiles(root, maxRetainedJobFailures); err != nil {
		t.Fatal(err)
	}
	matches, err := filepath.Glob(filepath.Join(root, ".update-job-*.json"))
	if err != nil || len(matches) != maxRetainedJobFailures {
		t.Fatalf("retained count=%d err=%v matches=%v", len(matches), err, matches)
	}
	for _, name := range matches {
		id := strings.TrimSuffix(strings.TrimPrefix(filepath.Base(name), prefix), ".json")
		// Oldest four (00..03) were pruned.
		if strings.HasSuffix(id, "000000000000") || strings.HasSuffix(id, "000000000001") || strings.HasSuffix(id, "000000000002") || strings.HasSuffix(id, "000000000003") {
			t.Fatalf("old failure retained: %s", name)
		}
	}
	for _, tc := range temps {
		_, err := os.Stat(filepath.Join(root, tc.name))
		if tc.remove && !os.IsNotExist(err) || !tc.remove && err != nil {
			t.Errorf("%s: want removed=%t, stat error=%v", tc.name, tc.remove, err)
		}
	}
}

func TestLateJobFailurePreservesNewerInstallation(t *testing.T) {
	const newer = `{"operationId":"11111111-2222-4333-8444-555555555555","result":"succeeded"}`
	for _, mode := range []string{"installer-failure", "permit-timeout"} {
		t.Run(mode, func(t *testing.T) {
			root, work := t.TempDir(), filepath.Join(t.TempDir(), "work")
			if err := os.Mkdir(work, 0700); err != nil {
				t.Fatal(err)
			}
			latest := filepath.Join(root, "last-operation.json")
			if err := os.WriteFile(latest, []byte(newer), 0600); err != nil {
				t.Fatal(err)
			}
			if mode == "installer-failure" {
				if err := os.WriteFile(filepath.Join(work, "permit"), nil, 0600); err != nil {
					t.Fatal(err)
				}
			}
			id := installerTestOperationID
			installer := filepath.Join(work, installerFileName(runtime.GOOS))
			if err := os.WriteFile(installer, []byte("exit 23\n"), 0600); err != nil {
				t.Fatal(err)
			}
			var cmd *exec.Cmd
			if runtime.GOOS == "windows" {
				action := windowsActionScript(work, installer, root, InstallerConfig{Selector: installerTestSelector}, "2.0.0", id, "synthetic")
				action = strings.Replace(action, "AddSeconds(120)", "AddSeconds(0)", 1)
				action = "function Unregister-ScheduledTask {}\n" + action
				cmd = exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encodePowerShell(action))
			} else {
				cmd = exec.Command("bash", "-c", unixRunner, "runner", work, installer, root, id, "2.0.0", "0")
			}
			out, err := cmd.CombinedOutput()
			if err == nil || (mode == "permit-timeout") != strings.Contains(string(out), "update receipt permit timed out") {
				t.Fatalf("unexpected job outcome: %v: %s", err, out)
			}
			if got, err := os.ReadFile(latest); err != nil || string(got) != newer {
				t.Fatalf("newer result changed: %q, %v", got, err)
			}
			if _, err := os.Stat(work); !os.IsNotExist(err) {
				t.Fatalf("job workspace remains: %v", err)
			}
			reported := make(chan string, 1)
			stop := watchFailure(latest, id, func(message string) { reported <- message })
			defer stop()
			select {
			case message := <-reported:
				if !strings.Contains(message, jobFailureName(id)) {
					t.Fatalf("wrong diagnostic: %s", message)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("job failure was not reported")
			}
		})
	}
}

func decodePowerShell(value string) ([]byte, error) {
	return base64.StdEncoding.DecodeString(value)
}

func decodeUTF16(value []byte) string {
	units := make([]uint16, len(value)/2)
	for index := range units {
		units[index] = binary.LittleEndian.Uint16(value[index*2:])
	}
	return string(utf16.Decode(units))
}
