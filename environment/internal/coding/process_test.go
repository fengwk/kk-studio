package coding

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	goruntime "runtime"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

type testWriteCloser struct{ bytes.Buffer }

func (testWriteCloser) Close() error { return nil }

type fakeProcess struct {
	stdout, stderr    io.ReadCloser
	wait              func(context.Context) (native.ProcessExit, error)
	spec              *native.ProcessSpec
	mu                sync.Mutex
	terminated        int
	terminateGrace    time.Duration
	terminateHeadroom time.Duration
	terminateErr      error
}

func (p *fakeProcess) PID() int                                             { return 1 }
func (p *fakeProcess) Stdin() io.WriteCloser                                { return &testWriteCloser{} }
func (p *fakeProcess) Stdout() io.ReadCloser                                { return p.stdout }
func (p *fakeProcess) Stderr() io.ReadCloser                                { return p.stderr }
func (p *fakeProcess) Wait(ctx context.Context) (native.ProcessExit, error) { return p.wait(ctx) }
func (p *fakeProcess) Terminate(ctx context.Context, grace time.Duration) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.terminated++
	p.terminateGrace = grace
	if deadline, ok := ctx.Deadline(); ok {
		p.terminateHeadroom = time.Until(deadline) - grace
	}
	return p.terminateErr
}

type fakeSupervisor struct{ process *fakeProcess }

type startSupervisor struct {
	start func(context.Context, native.ProcessSpec) (native.ManagedProcess, error)
}

func (s startSupervisor) Start(ctx context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	return s.start(ctx, spec)
}
func (startSupervisor) Close(context.Context) error { return nil }

type shellSupervisor struct{ home string }

type shellManagedProcess struct {
	command        *exec.Cmd
	stdin          io.WriteCloser
	stdout, stderr io.ReadCloser
	streamsDone    chan struct{}
	remainingReads int
	mu             sync.Mutex
	waited         bool
}

type shellPipeReader struct {
	io.ReadCloser
	onEOF func()
	once  sync.Once
}

func (r *shellPipeReader) Read(data []byte) (int, error) {
	n, err := r.ReadCloser.Read(data)
	if errors.Is(err, io.EOF) {
		r.once.Do(r.onEOF)
	}
	return n, err
}

func (s shellSupervisor) Start(ctx context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	command := exec.CommandContext(ctx, spec.Executable, spec.Args...)
	command.Dir = spec.Directory
	for _, entry := range os.Environ() {
		if !strings.HasPrefix(entry, "HOME=") {
			command.Env = append(command.Env, entry)
		}
	}
	command.Env = append(command.Env, "HOME="+s.home)
	stdin, err := command.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := command.StdoutPipe()
	if err != nil {
		return nil, err
	}
	stderr, err := command.StderrPipe()
	if err != nil {
		return nil, err
	}
	if err := command.Start(); err != nil {
		return nil, err
	}
	return &shellManagedProcess{command: command, stdin: stdin, stdout: stdout, stderr: stderr, streamsDone: make(chan struct{}), remainingReads: 2}, nil
}
func (shellSupervisor) Close(context.Context) error { return nil }

func (p *shellManagedProcess) PID() int              { return p.command.Process.Pid }
func (p *shellManagedProcess) Stdin() io.WriteCloser { return p.stdin }
func (p *shellManagedProcess) Stdout() io.ReadCloser {
	return &shellPipeReader{ReadCloser: p.stdout, onEOF: p.streamReadDone}
}
func (p *shellManagedProcess) Stderr() io.ReadCloser {
	return &shellPipeReader{ReadCloser: p.stderr, onEOF: p.streamReadDone}
}
func (p *shellManagedProcess) streamReadDone() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.remainingReads--
	if p.remainingReads == 0 {
		close(p.streamsDone)
	}
}
func (p *shellManagedProcess) Wait(context.Context) (native.ProcessExit, error) {
	<-p.streamsDone
	err := p.command.Wait()
	p.mu.Lock()
	p.waited = true
	p.mu.Unlock()
	if err != nil {
		var exitError *exec.ExitError
		if errors.As(err, &exitError) {
			code := exitError.ExitCode()
			return native.ProcessExit{Code: &code}, nil
		}
		return native.ProcessExit{}, err
	}
	code := 0
	return native.ProcessExit{Code: &code}, nil
}
func (p *shellManagedProcess) Terminate(context.Context, time.Duration) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.waited {
		return nil
	}
	return p.command.Process.Kill()
}

type failingReadCloser struct{ data []byte }

type closeOnWaitReadCloser struct {
	data   []byte
	closed chan struct{}
	once   sync.Once
}

type cancelOnReadCloser struct {
	ctx       context.Context
	ready     chan struct{}
	data      []byte
	readyOnce sync.Once
}

func (r *cancelOnReadCloser) Read(p []byte) (int, error) {
	if len(r.data) > 0 {
		n := copy(p, r.data)
		r.data = r.data[n:]
		if len(r.data) == 0 {
			r.readyOnce.Do(func() { close(r.ready) })
		}
		return n, nil
	}
	<-r.ctx.Done()
	return 0, io.ErrClosedPipe
}
func (*cancelOnReadCloser) Close() error { return nil }

func (r *closeOnWaitReadCloser) Read(p []byte) (int, error) {
	if len(r.data) > 0 {
		n := copy(p, r.data)
		r.data = r.data[n:]
		return n, nil
	}
	<-r.closed
	return 0, os.ErrClosed
}
func (r *closeOnWaitReadCloser) Close() error {
	r.once.Do(func() { close(r.closed) })
	return nil
}

func (r *failingReadCloser) Read(p []byte) (int, error) {
	if len(r.data) == 0 {
		return 0, errors.New("read failure")
	}
	n := copy(p, r.data)
	r.data = r.data[n:]
	return n, errors.New("read failure")
}
func (*failingReadCloser) Close() error { return nil }

func (s fakeSupervisor) Start(_ context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	if s.process.spec != nil {
		*s.process.spec = spec
	}
	return s.process, nil
}
func (fakeSupervisor) Close(context.Context) error { return nil }

// pi-base docs/tools/shell.zh-CN.md: large output remains available through a file and preview.
func TestProcessMergesOutputSpillsAndEmitsProgress(t *testing.T) {
	dataDir := t.TempDir()
	output := strings.Repeat("x", 100*1024)
	stderr := "stderr output\n"
	var processSpec native.ProcessSpec
	process := &fakeProcess{stdout: io.NopCloser(strings.NewReader(output)), stderr: io.NopCloser(strings.NewReader(stderr)), wait: func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil }, spec: &processSpec}
	var progress []runtime.CapabilityResult
	confirmed := 0
	workdir := filepath.Join(t.TempDir(), "working dir ' quote $ 中文")
	if err := os.Mkdir(workdir, 0o700); err != nil {
		t.Fatal(err)
	}
	provider := testProvider(t)
	result, err := provider.executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "call"}, runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process}, Progress: func(r runtime.CapabilityResult) error { progress = append(progress, r); return nil }, ConfirmExecutionExit: func() { confirmed++ }}, "printf output", workdir)
	wantArgs := []string{"-lc", `cd -- "$1" || exit 1; shift; printf output`, "bash", workdir}
	if processSpec.Executable != "bash" || processSpec.Directory != workdir || !reflect.DeepEqual(processSpec.Args, wantArgs) {
		t.Fatalf("process spec=%#v args=%#v", processSpec, processSpec.Args)
	}
	if err != nil || result.Error {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	var details struct {
		TextOutput struct {
			Path       string `json:"path"`
			TotalBytes int64  `json:"totalBytes"`
		} `json:"textOutput"`
		Process struct {
			Outcome  string `json:"outcome"`
			ExitCode int    `json:"exitCode"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	capturedText := readManagedText(t, provider, workdir, details.TextOutput.Path)
	if strings.ReplaceAll(capturedText, stderr, "") != output || strings.Count(capturedText, stderr) != 1 || len(capturedText) != len(output)+len(stderr) || details.TextOutput.TotalBytes != int64(len(output)+len(stderr)) || filepath.Ext(details.TextOutput.Path) != ".log" || details.Process.Outcome != "EXITED" || details.Process.ExitCode != 0 {
		t.Fatalf("details=%s captured=%d", result.Details, len(capturedText))
	}
	if confirmed != 1 {
		t.Fatalf("execution exit confirmations=%d want=1", confirmed)
	}
	if len(progress) == 0 {
		t.Fatal("expected live output partial")
	}
	var partial struct {
		Kind     string `json:"kind"`
		Mode     string `json:"mode"`
		Start    int64  `json:"startOffset"`
		End      int64  `json:"endOffset"`
		Observed int64  `json:"observedBytes"`
	}
	if err := json.Unmarshal(progress[0].Details, &partial); err != nil {
		t.Fatal(err)
	}
	if partial.Kind != "process.output" || partial.Mode != "APPEND" || partial.Start != 0 || partial.End <= 0 || partial.Observed < int64(len(progress[0].Contents[0].Text)) {
		t.Fatalf("partial=%#v", partial)
	}
}

func TestProcessUnknownExitStatusDoesNotAssumeZero(t *testing.T) {
	dataDir := t.TempDir()
	process := &fakeProcess{stdout: io.NopCloser(strings.NewReader("output")), stderr: io.NopCloser(strings.NewReader("")), wait: func(context.Context) (native.ProcessExit, error) { return native.ProcessExit{}, nil }}
	result, err := testProvider(t).executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "unknown-exit"}, runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process}}, "true", dataDir)
	if err != nil || result.Error || result.Contents[0].Text != "output" {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	var details map[string]any
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	processDetails := details["process"].(map[string]any)
	if processDetails["outcome"] != "EXITED" || processDetails["exitCode"] != nil || processDetails["signal"] != nil {
		t.Fatalf("unknown status was reported as known: %v", processDetails)
	}
}

// pi-base docs/tools/shell.zh-CN.md: timeout reports its actual budget and terminates the process tree.
func TestProcessTimeoutTerminatesAndReportsTimeoutOutcome(t *testing.T) {
	dataDir := t.TempDir()
	provider := testProvider(t)
	process := &fakeProcess{stdout: io.NopCloser(strings.NewReader("started\n")), stderr: io.NopCloser(strings.NewReader(""))}
	var result runtime.CapabilityResult
	synctest.Test(t, func(t *testing.T) {
		waits := 0
		process.wait = func(ctx context.Context) (native.ProcessExit, error) {
			waits++
			if ctx.Err() != nil {
				t.Fatal("deadline expired before Wait")
			}
			<-ctx.Done()
			return native.ProcessExit{}, ctx.Err()
		}
		// Advance the deadline only once execution blocks in Wait, not during setup.
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
		defer cancel()
		var err error
		result, err = provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "timeout", TimeoutMillis: 10}, runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process}}, "sleep 1", dataDir)
		if err != nil || !result.Error {
			t.Fatalf("result=%#v err=%v", result, err)
		}
		if waits != 1 {
			t.Fatalf("Wait calls=%d, want 1", waits)
		}
	})
	var details struct {
		Process struct {
			Outcome  string `json:"outcome"`
			ExitCode *int   `json:"exitCode"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	if details.Process.Outcome != "TIMED_OUT" || details.Process.ExitCode != nil || !strings.Contains(result.Contents[0].Text, "[Command timed out after 10 ms and was terminated. Captured output above may be incomplete; side effects already performed are not rolled back.]") {
		t.Fatalf("result=%#v", result)
	}
	process.mu.Lock()
	terminated := process.terminated
	grace := process.terminateGrace
	headroom := process.terminateHeadroom
	process.mu.Unlock()
	if terminated != 1 {
		t.Fatalf("terminate calls=%d", terminated)
	}
	if grace != 5*time.Second || headroom < time.Second {
		t.Fatalf("terminate grace=%s force-kill headroom=%s, want 5s grace with >=1s headroom", grace, headroom)
	}
}

// pi-base docs/tools/shell.zh-CN.md: foreground timeout is bounded; KK caps it at 24h.
func TestProcessAcceptsTimeoutAtMaximum(t *testing.T) {
	dir := t.TempDir()
	process := &fakeProcess{
		stdout: io.NopCloser(strings.NewReader("finished")),
		stderr: io.NopCloser(strings.NewReader("")),
		wait:   func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil },
	}
	result, err := testProvider(t).executeProcess(context.Background(),
		runtime.CapabilityCall{InvocationID: "at-limit", TimeoutMillis: 86400000},
		runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: dir}, Processes: fakeSupervisor{process}}, "true", dir)
	if err != nil || result.Error || len(result.Contents) == 0 || !strings.Contains(result.Contents[0].Text, "finished") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}

func TestProcessRejectsTimeoutAboveMaximum(t *testing.T) {
	confirmed := 0
	result, err := testProvider(t).executeProcess(context.Background(),
		runtime.CapabilityCall{InvocationID: "over-limit", TimeoutMillis: 86400001},
		runtime.CapabilityContext{ConfirmExecutionExit: func() { confirmed++ }}, "true", t.TempDir())
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "timeout_seconds must not exceed 86400") || confirmed != 1 {
		t.Fatalf("result=%#v err=%v confirmed=%d", result, err, confirmed)
	}
}

// pi-base docs/tools/shell.zh-CN.md: cancellation terminates the running process.
// Cancellation after the process starts terminates it and returns a cancelled result.
func TestProcessCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	waitStarted := make(chan struct{})
	process := &fakeProcess{
		stdout: io.NopCloser(strings.NewReader("running output")),
		stderr: io.NopCloser(strings.NewReader("")),
		wait: func(ctx context.Context) (native.ProcessExit, error) {
			close(waitStarted)
			<-ctx.Done()
			return native.ProcessExit{}, ctx.Err()
		},
	}
	confirmed := 0
	dataDir, workdir := t.TempDir(), t.TempDir()
	provider := testProvider(t)
	resultCh := make(chan runtime.CapabilityResult, 1)
	go func() {
		result, _ := provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "run-cancel"}, runtime.CapabilityContext{
			Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process}, ConfirmExecutionExit: func() { confirmed++ },
		}, "sleep 10", workdir)
		resultCh <- result
	}()
	<-waitStarted
	cancel()
	result := <-resultCh
	var details struct {
		Process struct {
			Outcome string `json:"outcome"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	if !result.Error || details.Process.Outcome != "CANCELLED" || !strings.Contains(result.Contents[0].Text, "Operation cancelled by the caller") || !strings.Contains(result.Contents[0].Text, "running output") {
		t.Fatalf("result=%#v", result)
	}
	process.mu.Lock()
	terminated := process.terminated
	process.mu.Unlock()
	if terminated != 1 || confirmed != 1 {
		t.Fatalf("terminated=%d confirmed=%d want one each", terminated, confirmed)
	}
}

// Cancellation during Start waits for the late process handle and converges it.
func TestProcessTerminateBeforeStart(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	startContext := make(chan context.Context, 1)
	resumeStart := make(chan struct{})
	process := &fakeProcess{
		stdout: io.NopCloser(strings.NewReader("")),
		stderr: io.NopCloser(strings.NewReader("")),
		wait:   func(ctx context.Context) (native.ProcessExit, error) { return native.ProcessExit{}, ctx.Err() },
	}
	supervisor := startSupervisor{start: func(ctx context.Context, _ native.ProcessSpec) (native.ManagedProcess, error) {
		startContext <- ctx
		<-resumeStart
		return process, nil
	}}
	confirmed := 0
	dataDir, workdir := t.TempDir(), t.TempDir()
	provider := testProvider(t)
	resultCh := make(chan runtime.CapabilityResult, 1)
	go func() {
		result, _ := provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "start-await-cancel"}, runtime.CapabilityContext{
			Config: config.DaemonConfig{DataDir: dataDir}, Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ },
		}, "sleep 10", workdir)
		resultCh <- result
	}()
	startedCtx := <-startContext
	cancel()
	<-startedCtx.Done()
	close(resumeStart)
	result := <-resultCh
	var details struct {
		Process struct {
			Outcome string `json:"outcome"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	process.mu.Lock()
	terminated := process.terminated
	process.mu.Unlock()
	if !result.Error || details.Process.Outcome != "CANCELLED" || terminated != 1 || confirmed != 1 {
		t.Fatalf("result=%#v terminated=%d confirmed=%d", result, terminated, confirmed)
	}
}

// A deadline during Start is propagated and the returned process is converged.
func TestProcessTimeoutDuringStartConvergesLateHandle(t *testing.T) {
	provider := testProvider(t)
	workdir, dataDir := t.TempDir(), t.TempDir()
	process := &fakeProcess{
		stdout: io.NopCloser(strings.NewReader("")),
		stderr: io.NopCloser(strings.NewReader("")),
		wait:   func(ctx context.Context) (native.ProcessExit, error) { return native.ProcessExit{}, ctx.Err() },
	}
	confirmed := 0
	var result runtime.CapabilityResult
	synctest.Test(t, func(t *testing.T) {
		supervisor := startSupervisor{start: func(ctx context.Context, _ native.ProcessSpec) (native.ManagedProcess, error) {
			if ctx.Err() != nil {
				t.Fatal("deadline expired before Start")
			}
			// Return the late handle only after the deadline expires inside Start.
			<-ctx.Done()
			if ctx.Err() != context.DeadlineExceeded {
				t.Fatalf("Start context error = %v, want deadline exceeded", ctx.Err())
			}
			return process, nil
		}}
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
		defer cancel()
		var err error
		result, err = provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "start-await-timeout", TimeoutMillis: 5000}, runtime.CapabilityContext{
			Config: config.DaemonConfig{DataDir: dataDir}, Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ },
		}, "sleep 10", workdir)
		if err != nil {
			t.Fatal(err)
		}
	})
	var details struct {
		Process struct {
			Outcome string `json:"outcome"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	process.mu.Lock()
	terminated := process.terminated
	process.mu.Unlock()
	if !result.Error || details.Process.Outcome != "TIMED_OUT" || !strings.Contains(result.Contents[0].Text, "timed out") || terminated != 1 || confirmed != 1 {
		t.Fatalf("result=%#v terminated=%d confirmed=%d", result, terminated, confirmed)
	}
}

// A supervisor that cannot converge a cancelled start must not claim cancellation.
func TestProcessAbortStartFailure(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	startContext := make(chan context.Context, 1)
	resumeStart := make(chan struct{})
	supervisor := startSupervisor{start: func(ctx context.Context, _ native.ProcessSpec) (native.ManagedProcess, error) {
		startContext <- ctx
		<-resumeStart
		return nil, native.ErrScopeNotConverged
	}}
	confirmed := 0
	dataDir, workdir := t.TempDir(), t.TempDir()
	provider := testProvider(t)
	resultCh := make(chan runtime.CapabilityResult, 1)
	go func() {
		result, _ := provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "start-not-converged"}, runtime.CapabilityContext{
			Config: config.DaemonConfig{DataDir: dataDir}, Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ },
		}, "sleep 10", workdir)
		resultCh <- result
	}()
	startedCtx := <-startContext
	cancel()
	<-startedCtx.Done()
	close(resumeStart)
	result := <-resultCh
	if !result.Error || !strings.Contains(result.Contents[0].Text, "process scope termination not converged") || !strings.Contains(string(result.Details), `"code":"FAILED"`) || confirmed != 0 {
		t.Fatalf("result=%#v confirmed=%d", result, confirmed)
	}
}

// A start call returning the cancelled context is reported as cancellation, not failure.
func TestProcessStartAwaitCancelledError(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	startContext := make(chan context.Context, 1)
	resumeStart := make(chan struct{})
	supervisor := startSupervisor{start: func(ctx context.Context, _ native.ProcessSpec) (native.ManagedProcess, error) {
		startContext <- ctx
		<-resumeStart
		return nil, ctx.Err()
	}}
	confirmed := 0
	dataDir, workdir := t.TempDir(), t.TempDir()
	provider := testProvider(t)
	resultCh := make(chan runtime.CapabilityResult, 1)
	go func() {
		result, _ := provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "start-cancelled-error"}, runtime.CapabilityContext{
			Config: config.DaemonConfig{DataDir: dataDir}, Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ },
		}, "sleep 10", workdir)
		resultCh <- result
	}()
	startedCtx := <-startContext
	cancel()
	<-startedCtx.Done()
	close(resumeStart)
	result := <-resultCh
	if !result.Error || !strings.Contains(string(result.Details), `"code":"CANCELLED"`) || !strings.Contains(result.Contents[0].Text, "Operation cancelled by the caller") || confirmed != 1 {
		t.Fatalf("result=%#v confirmed=%d", result, confirmed)
	}
}

// The wrapper restores workdir after a login profile changes directories.
func TestProcessWorkdirRestoredAfterLoginProfile(t *testing.T) {
	if goruntime.GOOS == "windows" {
		t.Skip("the integration fixture requires POSIX bash")
	}
	bash := "/bin/bash"
	if _, err := os.Stat(bash); err != nil {
		t.Skipf("bash is unavailable: %v", err)
	}
	home := t.TempDir()
	if err := os.WriteFile(filepath.Join(home, ".bash_profile"), []byte("cd -- \"$HOME\"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	workdir := filepath.Join(t.TempDir(), "work ' $ 中文")
	if err := os.Mkdir(workdir, 0o700); err != nil {
		t.Fatal(err)
	}
	dataDir := t.TempDir()
	result, err := testProvider(t).executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "profile-workdir", TimeoutMillis: 5000}, runtime.CapabilityContext{
		Config: config.DaemonConfig{DataDir: dataDir, BashExecutable: &bash}, Processes: shellSupervisor{home: home},
	}, "pwd", workdir)
	if err != nil || result.Error || result.Contents[0].Text != workdir+"\n" {
		t.Fatalf("result=%#v err=%v want path=%q", result, err, workdir)
	}
}

func TestProcessAlreadyCancelledHasTerminalDetails(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	confirmed := 0
	started := 0
	supervisor := startSupervisor{start: func(context.Context, native.ProcessSpec) (native.ManagedProcess, error) {
		started++
		return nil, errors.New("unexpected start")
	}}
	result, err := testProvider(t).executeProcess(ctx, runtime.CapabilityCall{InvocationID: "cancel"}, runtime.CapabilityContext{Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ }}, "true", filepath.Clean(t.TempDir()))
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "[Operation cancelled by the caller.") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	var details struct {
		Process struct {
			Outcome  string `json:"outcome"`
			ExitCode *int   `json:"exitCode"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	if details.Process.Outcome != "CANCELLED" || details.Process.ExitCode != nil {
		t.Fatalf("details=%s", result.Details)
	}
	if confirmed != 1 || started != 0 {
		t.Fatalf("execution exit confirmations=%d starts=%d want=1/0", confirmed, started)
	}
}

// TimeoutMillis is enforced by the caller context, not by a capability-owned timer.
func TestProcessDoesNotCreateTimeoutTimer(t *testing.T) {
	process := &fakeProcess{
		stdout: io.NopCloser(strings.NewReader("done")),
		stderr: io.NopCloser(strings.NewReader("")),
		wait: func(context.Context) (native.ProcessExit, error) {
			time.Sleep(20 * time.Millisecond)
			return testProcessExit(0), nil
		},
	}
	result, err := testProvider(t).executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "no-owned-timer", TimeoutMillis: 1}, runtime.CapabilityContext{
		Config: config.DaemonConfig{DataDir: t.TempDir()}, Processes: fakeSupervisor{process},
	}, "true", t.TempDir())
	if err != nil || result.Error || !strings.Contains(result.Contents[0].Text, "done") || !strings.Contains(string(result.Details), `"outcome":"EXITED"`) {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}

// An already-expired deadline returns TIMED_OUT without starting a process.
func TestProcessPreTimeoutDoesNotStartSupervisor(t *testing.T) {
	started := 0
	supervisor := startSupervisor{start: func(context.Context, native.ProcessSpec) (native.ManagedProcess, error) {
		started++
		return nil, errors.New("unexpected start")
	}}
	ctx, cancel := context.WithDeadline(context.Background(), time.Unix(1, 0))
	defer cancel()
	confirmed := 0
	result, err := testProvider(t).executeProcess(ctx, runtime.CapabilityCall{InvocationID: "pre-timeout", TimeoutMillis: 10}, runtime.CapabilityContext{
		Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ },
	}, "true", t.TempDir())
	if err != nil || !result.Error || started != 0 || confirmed != 1 || !strings.Contains(string(result.Details), `"outcome":"TIMED_OUT"`) {
		t.Fatalf("result=%#v started=%d confirmed=%d err=%v", result, started, confirmed, err)
	}
}

func TestProcessCapabilityRejectsMissingCommand(t *testing.T) {
	call := runtime.CapabilityCall{InvocationID: "missing", Arguments: json.RawMessage(`{"command":" "}`)}
	result, err := Provider{}.processCapability(context.Background(), call, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "command must be a non-empty string") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}

func TestProcessCapabilityRejectsInvalidWorkdirBeforeStarting(t *testing.T) {
	arguments, err := json.Marshal(map[string]string{"command": "true", "workdir": filepath.Join(t.TempDir(), "missing")})
	if err != nil {
		t.Fatal(err)
	}
	call := runtime.CapabilityCall{InvocationID: "bad-workdir", Arguments: arguments}
	started, confirmed := 0, 0
	supervisor := startSupervisor{start: func(context.Context, native.ProcessSpec) (native.ManagedProcess, error) {
		started++
		return nil, errors.New("unexpected process start")
	}}
	result, err := Provider{}.processCapability(context.Background(), call, runtime.CapabilityContext{
		Processes: supervisor, ConfirmExecutionExit: func() { confirmed++ },
	})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "workdir does not exist:") || started != 0 || confirmed != 1 {
		t.Fatalf("result=%#v started=%d confirmed=%d err=%v", result, started, confirmed, err)
	}
}

func TestProcessProgressFailureDoesNotStopOutputCapture(t *testing.T) {
	dataDir := t.TempDir()
	output := strings.Repeat("progress-failure\n", 6000)
	process := &fakeProcess{stdout: io.NopCloser(strings.NewReader(output)), stderr: io.NopCloser(strings.NewReader("")), wait: func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil }}
	progressCalls := 0
	provider := testProvider(t)
	result, err := provider.executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "progress-failure"}, runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process}, Progress: func(runtime.CapabilityResult) error {
		progressCalls++
		return errors.New("progress transport unavailable")
	}}, "printf output", dataDir)
	if err != nil || result.Error {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	var details struct {
		TextOutput struct {
			Path string `json:"path"`
		} `json:"textOutput"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	captured := readManagedText(t, provider, dataDir, details.TextOutput.Path)
	if captured != output {
		t.Fatalf("captured=%d want=%d", len(captured), len(output))
	}
	if progressCalls != 1 {
		t.Fatalf("progress calls=%d want=1", progressCalls)
	}
}

func TestProcessEmitterAppendOffsetsAndSnapshot(t *testing.T) {
	var partials []runtime.CapabilityResult
	emitter := &processEmitter{callID: "partial", progress: func(result runtime.CapabilityResult) error {
		partials = append(partials, result)
		return nil
	}, stopped: func() bool { return false }}
	emitter.Write([]byte("prefix"))
	emitter.Flush()
	emitter.Snapshot("bounded tail")
	if len(partials) != 2 {
		t.Fatalf("partials=%d", len(partials))
	}
	var appendDetails, snapshotDetails map[string]any
	if err := json.Unmarshal(partials[0].Details, &appendDetails); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(partials[1].Details, &snapshotDetails); err != nil {
		t.Fatal(err)
	}
	if appendDetails["mode"] != "APPEND" || appendDetails["startOffset"] != float64(0) || appendDetails["endOffset"] != float64(6) || partials[0].Contents[0].Text != "prefix" {
		t.Fatalf("append=%v content=%q", appendDetails, partials[0].Contents[0].Text)
	}
	if snapshotDetails["mode"] != "SNAPSHOT" || snapshotDetails["startOffset"] != float64(6) || snapshotDetails["endOffset"] != float64(6) || partials[1].Contents[0].Text != "bounded tail" {
		t.Fatalf("snapshot=%v content=%q", snapshotDetails, partials[1].Contents[0].Text)
	}
}

// A write after the 150ms idle interval flushes pending live output.
func TestProcessEmitterFlushesAfterInterval(t *testing.T) {
	if liveFlushInterval != 150*time.Millisecond {
		t.Fatalf("live flush interval=%s want=150ms", liveFlushInterval)
	}
	var partials []runtime.CapabilityResult
	emitter := &processEmitter{callID: "interval", progress: func(result runtime.CapabilityResult) error {
		partials = append(partials, result)
		return nil
	}, stopped: func() bool { return false }, lastFlush: time.Now()}
	emitter.Write([]byte("pending"))
	if len(partials) != 0 {
		t.Fatalf("unexpired interval flushed early: %d partials", len(partials))
	}
	emitter.lastFlush = time.Now().Add(-liveFlushInterval)
	emitter.Write([]byte(" tail"))
	if len(partials) != 1 || partials[0].Contents[0].Text != "pending tail" {
		t.Fatalf("interval flush partials=%#v", partials)
	}
}

// Live APPEND chunks preserve multibyte characters crossing the 64 KiB boundary.
func TestProcessUTF8Boundary(t *testing.T) {
	for _, character := range []string{"é", "中", "🚀"} {
		t.Run(character, func(t *testing.T) {
			data := []byte(strings.Repeat("a", livePartialBytes-1) + character + "\n")
			var partials []runtime.CapabilityResult
			emitter := &processEmitter{callID: "utf8-boundary", progress: func(result runtime.CapabilityResult) error {
				partials = append(partials, result)
				return nil
			}, stopped: func() bool { return false }, lastFlush: time.Now()}
			emitter.Write(data)
			if len(partials) != 2 {
				t.Fatalf("partial chunks=%d want=2", len(partials))
			}
			var output strings.Builder
			offset := int64(0)
			for _, partial := range partials {
				var details struct {
					Mode     string `json:"mode"`
					Start    int64  `json:"startOffset"`
					End      int64  `json:"endOffset"`
					Observed int64  `json:"observedBytes"`
				}
				if err := json.Unmarshal(partial.Details, &details); err != nil {
					t.Fatal(err)
				}
				text := partial.Contents[0].Text
				if details.Mode != "APPEND" || details.Start != offset || details.End-offset != int64(len(text)) || details.Observed != int64(len(data)) {
					t.Fatalf("partial=%#v details=%#v offset=%d", partial, details, offset)
				}
				output.WriteString(text)
				offset = details.End
			}
			if offset != int64(len(data)) || output.String() != string(data) || strings.Contains(output.String(), "�") {
				t.Fatalf("offset=%d text matches=%v", offset, output.String() == string(data))
			}
		})
	}
}

func TestProcessConvergenceFailureDoesNotConfirmExecutionExit(t *testing.T) {
	process := &fakeProcess{stdout: io.NopCloser(strings.NewReader("")), stderr: io.NopCloser(strings.NewReader("")), wait: func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil }, terminateErr: errors.New("scope still active")}
	confirmed := 0
	result, err := testProvider(t).executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "not-converged"}, runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: t.TempDir()}, Processes: fakeSupervisor{process}, ConfirmExecutionExit: func() { confirmed++ }}, "true", t.TempDir())
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "process scope did not converge; processes may still be running") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	if confirmed != 0 {
		t.Fatalf("execution exit confirmations=%d want=0", confirmed)
	}
}

type synchronousPipeReader struct {
	*io.PipeReader
	writerExited <-chan struct{}
}

func (r synchronousPipeReader) Close() error {
	<-r.writerExited // Model a Close that cannot cancel a pending synchronous read.
	return r.PipeReader.Close()
}

// A writer that survives a scope failure must not delay reporting non-convergence
// until pipe EOF.
func TestProcessConvergenceFailureDoesNotWaitForPipeEOF(t *testing.T) {
	reader, writer := io.Pipe()
	writerExited := make(chan struct{})
	defer func() {
		_ = writer.Close()
		close(writerExited)
	}()
	scopeErr := &native.ProcessScopeNotConvergedError{Cause: errors.New("scope still active")}
	process := &fakeProcess{
		stdout: synchronousPipeReader{reader, writerExited},
		stderr: io.NopCloser(strings.NewReader("")),
		wait: func(context.Context) (native.ProcessExit, error) {
			_, _ = writer.Write([]byte("prefix")) // Ensure the reader has started.
			return native.ProcessExit{}, scopeErr
		},
		terminateErr: scopeErr,
	}
	provider, workdir := testProvider(t), t.TempDir()
	confirmed := 0
	done := make(chan runtime.CapabilityResult, 1)
	go func() {
		result, _ := provider.executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "unclosed-output"}, runtime.CapabilityContext{
			Processes: fakeSupervisor{process}, ConfirmExecutionExit: func() { confirmed++ },
		}, "true", workdir)
		done <- result
	}()
	select {
	case result := <-done:
		if !result.Error || !strings.Contains(result.Contents[0].Text, "process scope did not converge; processes may still be running") || confirmed != 0 {
			t.Fatalf("result=%#v confirmations=%d", result, confirmed)
		}
	case <-time.After(time.Second):
		t.Fatal("shell did not return while the pipe writer was still open")
	}
}

func TestProcessReadErrorPreservesCapturedPrefix(t *testing.T) {
	dataDir := t.TempDir()
	process := &fakeProcess{
		stdout: &failingReadCloser{data: []byte("captured prefix")},
		stderr: io.NopCloser(strings.NewReader("")),
		wait:   func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil },
	}
	result, err := testProvider(t).executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "read-error"}, runtime.CapabilityContext{Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process}}, "true", dataDir)
	if err != nil || !result.Error {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	text := result.Contents[0].Text
	if !strings.HasPrefix(text, "captured prefix") || !strings.Contains(text, "the process output stream failed while reading.") {
		t.Fatalf("text=%q", text)
	}
}

// A supervisor may close output pipes after a successful Wait; that is not a process read failure.
func TestProcessWaitClosedOutputStreamsAfterNaturalExit(t *testing.T) {
	dataDir := t.TempDir()
	stdout := &closeOnWaitReadCloser{data: []byte("captured prefix"), closed: make(chan struct{})}
	process := &fakeProcess{
		stdout: stdout,
		stderr: io.NopCloser(strings.NewReader("")),
		wait: func(context.Context) (native.ProcessExit, error) {
			_ = stdout.Close()
			return testProcessExit(0), nil
		},
	}
	result, err := testProvider(t).executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "wait-closed"}, runtime.CapabilityContext{
		Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process},
	}, "true", dataDir)
	if err != nil || result.Error || !strings.Contains(result.Contents[0].Text, "captured prefix") || strings.Contains(result.Contents[0].Text, "output stream failed while reading") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}

// A stream closing because of caller cancellation preserves its captured prefix and CANCELLED outcome.
func TestProcessCancellationToleratesPrematureStreamClose(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	stdout := &cancelOnReadCloser{ctx: ctx, ready: make(chan struct{}), data: []byte("keep this output")}
	process := &fakeProcess{
		stdout: stdout,
		stderr: io.NopCloser(strings.NewReader("")),
		wait:   func(ctx context.Context) (native.ProcessExit, error) { return native.ProcessExit{}, ctx.Err() },
	}
	provider := testProvider(t)
	workdir, dataDir := t.TempDir(), t.TempDir()
	resultCh := make(chan runtime.CapabilityResult, 1)
	go func() {
		result, _ := provider.executeProcess(ctx, runtime.CapabilityCall{InvocationID: "cancel-close"}, runtime.CapabilityContext{
			Config: config.DaemonConfig{DataDir: dataDir}, Processes: fakeSupervisor{process},
		}, "sleep 10", workdir)
		resultCh <- result
	}()
	<-stdout.ready
	cancel()
	result := <-resultCh
	var details struct {
		Process struct {
			Outcome string `json:"outcome"`
		} `json:"process"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	if !result.Error || details.Process.Outcome != "CANCELLED" || !strings.Contains(result.Contents[0].Text, "keep this output") || strings.Contains(result.Contents[0].Text, "output stream failed while reading") {
		t.Fatalf("result=%#v details=%#v", result, details)
	}
}

func testProcessExit(code int) native.ProcessExit {
	return native.ProcessExit{Code: &code}
}
