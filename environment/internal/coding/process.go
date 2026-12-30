package coding

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

const (
	livePartialBytes  = 64 * 1024
	liveFlushInterval = 150 * time.Millisecond
	terminateGrace    = 5 * time.Second
	// terminateTimeout bounds how long one process scope may take to converge,
	// reserving force-kill headroom after terminateGrace expires.
	terminateTimeout  = terminateGrace + 2*time.Second
	streamBufferBytes = 32 * 1024
)

// executeProcess runs the supplied shell command under native process-tree supervision.
func (p Provider) executeProcess(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext, command, workdir string) (runtime.CapabilityResult, error) {
	executionExited := true
	var capture *outputCapture
	defer func() {
		closeProcessOutputBeforeExitConfirmation(func() {
			if capture != nil {
				capture.Close()
			}
		}, executionExited, capability.ConfirmExecutionExit)
	}()
	if call.TimeoutMillis > int64((24*time.Hour)/time.Millisecond) {
		return errorResult(call.InvocationID, rejectInput("timeout_seconds must not exceed 86400")), nil
	}
	if strings.TrimSpace(command) == "" {
		return errorResult(call.InvocationID, rejectInput("command must be a non-empty string")), nil
	}
	if !filepath.IsAbs(workdir) {
		return errorResult(call.InvocationID, rejectInput("workdir must be absolute")), nil
	}
	if err := ctx.Err(); err != nil {
		return terminatedBeforeStart(call, err)
	}
	if capability.Processes == nil {
		return errorResult(call.InvocationID, failServiceUnavailable("process supervisor is unavailable")), nil
	}
	if p.Temp == nil {
		return errorResult(call.InvocationID, failServiceUnavailable("temporary output storage is unavailable")), nil
	}
	outputCWD := workdir // Direct capability calls have no frozen session placement.
	var outputSecret []byte
	spec := processSpec(capability.Config.BashExecutable, command, workdir)
	if capability.Execution.ExecutionID != 0 || capability.Execution.ControlID != 0 {
		if capability.Execution.ExecutionID <= 0 || capability.Execution.ControlID <= 0 || capability.ExecutionRegistry == nil || capability.ExecutionIPCAddress == "" || capability.CLIExecutable == "" {
			return errorResult(call.InvocationID, failServiceUnavailable("execution CLI forwarding is unavailable")), nil
		}
		handle, revoke, issueErr := capability.ExecutionRegistry.Issue(ctx,
			executionipc.Identity{ExecutionID: capability.Execution.ExecutionID, ControlID: capability.Execution.ControlID, EnvironmentOwner: capability.Execution.EnvironmentOwner, CWD: capability.Execution.CWD})
		if issueErr != nil {
			return errorResult(call.InvocationID, failServiceUnavailable("execution CLI forwarding is unavailable")), nil
		}
		defer revoke()
		outputSecret = []byte(handle)
		outputCWD = capability.Execution.CWD
		env, envErr := executionipc.Environment(capability.ExecutionIPCAddress, handle, capability.CLIExecutable, "")
		if envErr != nil {
			return errorResult(call.InvocationID, failServiceUnavailable("execution CLI forwarding is unavailable")), nil
		}
		// Keep the login shell's PATH, taking the prefix in the shell's own path syntax.
		if p.SessionEnvironment != nil {
			for key, value := range p.SessionEnvironment() {
				spec.Env = append(spec.Env, key+"="+value)
			}
		}
		spec.Env = append(spec.Env, env[:2]...)
		spec.Args = append(spec.Args, filepath.ToSlash(filepath.Dir(capability.CLIExecutable)))
		spec.Args[1] = `kk_cli_dir=$(cd -- "$2" && pwd) || exit 1; export PATH="$kk_cli_dir:$PATH"; unset kk_cli_dir; cd -- "$1" || exit 1; shift 2; ` + command
	}
	capture = newOutputCapture(p.Temp, outputCWD, call.InvocationID)
	process, err := capability.Processes.Start(ctx, spec)
	if err != nil {
		executionExited = !errors.Is(err, native.ErrScopeNotConverged)
		if executionExited && ctx.Err() != nil {
			return terminatedBeforeStart(call, ctx.Err())
		}
		return errorResult(call.InvocationID, failRun(err.Error(), "FAILED")), nil
	}
	executionExited = false
	run := &processRun{ctx: ctx, process: process, capture: capture, terminate: terminateOnce(process)}
	run.collect(call, capability.Progress, outputSecret)
	executionExited = run.exited()
	if run.scopeFailed() {
		return errorResult(call.InvocationID, failRun("the process scope did not converge; processes may still be running", "FAILED")), nil
	}
	if run.readErr != nil && ctx.Err() == nil {
		return streamFailureResult(capture), nil
	}
	if run.waitErr != nil && ctx.Err() == nil {
		return errorResult(call.InvocationID, failRun(run.waitErr.Error(), "FAILED")), nil
	}
	return exitResult(call, capture, run), nil
}

// processSpec wraps the command so that it starts in workdir under the configured shell.
func processSpec(bashExecutable *string, command, workdir string) native.ProcessSpec {
	shell := "bash"
	if bashExecutable != nil && *bashExecutable != "" {
		shell = *bashExecutable
	}
	return native.ProcessSpec{Executable: shell, Args: []string{"-lc", `cd -- "$1" || exit 1; shift; ` + command, "bash", workdir}, Directory: workdir}
}

// processRun holds the state of one started process until its output has been read.
type processRun struct {
	ctx       context.Context
	process   native.ManagedProcess
	capture   *outputCapture
	terminate func() error
	// readErr joins the stream failures that were not caused by the wait itself.
	readErr        error
	terminationErr error
	waitErr        error
	exit           native.ProcessExit
}

// collect drains both output streams after a proven exit, or seals output on scope failure.
func (r *processRun) collect(call runtime.CapabilityCall, progress runtime.Progress, outputSecret []byte) {
	_ = r.process.Stdin().Close()
	emitter := &processEmitter{callID: call.InvocationID, progress: progress, stopped: func() bool { return r.ctx.Err() != nil }, lastFlush: time.Now()}
	stopProgress := make(chan struct{})
	var progressWait sync.WaitGroup
	if progress != nil {
		progressWait.Add(1)
		go func() {
			defer progressWait.Done()
			ticker := time.NewTicker(liveFlushInterval)
			defer ticker.Stop()
			for {
				select {
				case <-ticker.C:
					emitter.Flush()
				case <-stopProgress:
					return
				}
			}
		}()
	}
	defer func() { close(stopProgress); progressWait.Wait() }()
	readErrors := make(chan error, 2)
	var outputMu sync.Mutex
	var outputStopped atomic.Bool
	var truncationReported bool
	emit := func(data []byte) {
		r.capture.Write(data)
		emitter.Write(data)
		if !truncationReported && r.capture.IsCaptureTruncated() {
			truncationReported = true
			emitter.Snapshot(r.capture.CaptureTruncatedTailPreview())
		}
	}
	// Redact each stream before merging (another stream may interleave two reads)
	// and check the merged output too, before it reaches either sink.
	merged := outputRedactor{secret: outputSecret}
	emitMerged := func(data []byte) { merged.write(data, emit) }
	var readers sync.WaitGroup
	var closeStreams []func()
	for _, stream := range []io.ReadCloser{r.process.Stdout(), r.process.Stderr()} {
		closeStream := sync.OnceFunc(func() { _ = stream.Close() })
		closeStreams = append(closeStreams, closeStream)
		readers.Go(func() {
			defer closeStream()
			redactor := outputRedactor{secret: outputSecret}
			buffer := make([]byte, streamBufferBytes)
			for !outputStopped.Load() {
				n, readErr := stream.Read(buffer)
				outputMu.Lock()
				if outputStopped.Load() {
					outputMu.Unlock()
					return
				}
				if n > 0 {
					redactor.write(buffer[:n], emitMerged)
				}
				if readErr != nil {
					redactor.flush(emitMerged)
				}
				outputMu.Unlock()
				if readErr != nil {
					if !errors.Is(readErr, io.EOF) {
						readErrors <- readErr
						_ = r.terminate()
					}
					return
				}
			}
		})
	}
	r.exit, r.waitErr = r.process.Wait(r.ctx)
	r.terminationErr = r.terminate()
	if r.scopeFailed() {
		// Seal the sinks after any in-flight publication, then close without
		// joining: a surviving writer can block both Read and Close.
		outputMu.Lock()
		outputStopped.Store(true)
		outputMu.Unlock()
		for _, closeStream := range closeStreams {
			go closeStream()
		}
		return
	}
	readers.Wait()
	merged.flush(emit)
	emitter.Flush()
	r.readErr = joinStreamErrors(readErrors, r.waitErr)
}

func (r *processRun) scopeFailed() bool {
	return r.terminationErr != nil || errors.Is(r.waitErr, native.ErrScopeNotConverged)
}

// joinStreamErrors keeps the stream failures that no normal wait explains.
func joinStreamErrors(readErrors chan error, waitErr error) error {
	var joined error
	for len(readErrors) > 0 {
		streamErr := <-readErrors
		streamClosedByWait := errors.Is(streamErr, os.ErrClosed) && waitErr == nil
		if !streamClosedByWait {
			joined = errors.Join(joined, streamErr)
		}
	}
	return joined
}

// exited reports whether no process of the scope survives.
func (r *processRun) exited() bool {
	return !r.scopeFailed() && (r.waitErr == nil || r.ctx.Err() != nil)
}

// terminateOnce returns a terminate function that runs the scope termination at most once.
func terminateOnce(process native.ManagedProcess) func() error {
	var once sync.Once
	var err error
	return func() error {
		once.Do(func() {
			termCtx, cancel := context.WithTimeout(context.Background(), terminateTimeout)
			defer cancel()
			err = process.Terminate(termCtx, terminateGrace)
		})
		return err
	}
}

// streamFailureResult reports output that could not be read even though the process exited.
func streamFailureResult(capture *outputCapture) runtime.CapabilityResult {
	result := capture.Finish(true, "")
	result.Error = true
	result.Contents[0].Text += "\n\n" + guideText("the process output stream failed while reading", "FAILED", verifyEffectNextAction)
	result.Contents[0].Size = int64(len(result.Contents[0].Text))
	var details map[string]any
	if err := json.Unmarshal(result.Details, &details); err != nil {
		details = make(map[string]any)
	}
	details["code"] = "FAILED"
	details["process"] = map[string]string{"outcome": "EXITED"}
	result.Details = mustJSON(details)
	return result
}

// exitResult reports how the process ended: its outcome note, exit code or signal.
func exitResult(call runtime.CapabilityCall, capture *outputCapture, run *processRun) runtime.CapabilityResult {
	outcome := run.outcome(call)
	result := capture.Finish(outcome.failed, outcome.note)
	var details map[string]any
	if err := json.Unmarshal(result.Details, &details); err != nil {
		details = make(map[string]any)
	}
	processDetails := map[string]any{"outcome": outcome.outcome}
	if outcome.failed {
		code := "FAILED"
		if outcome.outcome == "CANCELLED" {
			code = "CANCELLED"
		} else if outcome.outcome == "TIMED_OUT" {
			code = "TIMEOUT"
		}
		details["code"] = code
	}
	naturalExit := run.ctx.Err() == nil && run.waitErr == nil
	if naturalExit && outcome.exitCode != nil {
		processDetails["exitCode"] = *outcome.exitCode
	}
	if naturalExit && run.exit.Signal != nil {
		processDetails["signal"] = *run.exit.Signal
	}
	details["process"] = processDetails
	result.Details = mustJSON(details)
	return result
}

// processOutcome is the reported ending of one process.
type processOutcome struct {
	outcome  string
	note     string
	failed   bool
	exitCode *int
}

// outcome derives the reported ending from the context, the wait error and the exit status.
func (r *processRun) outcome(call runtime.CapabilityCall) processOutcome {
	outcome := processOutcome{outcome: "EXITED"}
	switch {
	case errors.Is(r.ctx.Err(), context.DeadlineExceeded):
		outcome.outcome = "TIMED_OUT"
		outcome.failed = true
		outcome.note = fmt.Sprintf("[Command timed out after %d ms and was terminated. Captured output above may be incomplete; side effects already performed are not rolled back.]", call.TimeoutMillis)
	case errors.Is(r.ctx.Err(), context.Canceled):
		outcome.outcome = "CANCELLED"
		outcome.failed = true
		outcome.note = "[Operation cancelled by the caller. Captured output above may be incomplete; side effects already performed are not rolled back.]"
	case r.waitErr != nil:
		outcome.failed = true
	case r.exit.Signal != nil:
		outcome.failed = true
		outcome.note = fmt.Sprintf("[Command was terminated by signal %s.]", *r.exit.Signal)
	case r.exit.Code != nil:
		code := *r.exit.Code
		outcome.exitCode = &code
		if code != 0 {
			outcome.failed = true
			outcome.note = fmt.Sprintf("[Command exited with code %d.]", code)
		}
	}
	return outcome
}

func closeProcessOutputBeforeExitConfirmation(closeOutput func(), executionExited bool, confirm func()) {
	closeOutput()
	if executionExited && confirm != nil {
		confirm()
	}
}

type processEmitter struct {
	mu         sync.Mutex
	callID     string
	progress   runtime.Progress
	stopped    func() bool
	pending    []byte
	observed   int64
	nextOffset int64
	lastFlush  time.Time
	disabled   bool
}

func (e *processEmitter) Write(data []byte) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.observed += int64(len(data))
	e.pending = append(e.pending, data...)
	if len(e.pending) >= livePartialBytes || time.Since(e.lastFlush) >= liveFlushInterval {
		e.flushLocked()
	}
}

func (e *processEmitter) Flush() {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.flushLocked()
}

func (e *processEmitter) Snapshot(text string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.flushLocked()
	if e.disabled || e.progress == nil || e.stopped() || text == "" {
		return
	}
	partial := runtime.CapabilityResult{CallID: e.callID, Details: mustJSON(map[string]any{"kind": "process.output", "mode": "SNAPSHOT", "startOffset": e.nextOffset, "endOffset": e.nextOffset, "observedBytes": e.observed}), Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}}}
	if err := e.progress(partial); err != nil {
		e.disabled = true
	}
}

func (e *processEmitter) flushLocked() {
	for len(e.pending) > 0 {
		take := alignUTF8(e.pending, min(len(e.pending), livePartialBytes))
		if take == 0 {
			return
		}
		text := strings.ToValidUTF8(string(e.pending[:take]), "�")
		start, end := e.nextOffset, e.nextOffset+int64(take)
		e.pending = append(e.pending[:0], e.pending[take:]...)
		e.nextOffset = end
		if !e.disabled && e.progress != nil && !e.stopped() {
			partial := runtime.CapabilityResult{CallID: e.callID, Details: mustJSON(map[string]any{"kind": "process.output", "mode": "APPEND", "startOffset": start, "endOffset": end, "observedBytes": e.observed}), Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}}}
			if err := e.progress(partial); err != nil {
				e.disabled = true
			}
		}
	}
	e.lastFlush = time.Now()
}

func terminatedBeforeStart(call runtime.CapabilityCall, reason error) (runtime.CapabilityResult, error) {
	outcome, note := "CANCELLED", "[Operation cancelled by the caller. Captured output above may be incomplete; side effects already performed are not rolled back.]"
	if errors.Is(reason, context.DeadlineExceeded) {
		outcome = "TIMED_OUT"
		note = fmt.Sprintf("[Command timed out after %d ms and was terminated. Captured output above may be incomplete; side effects already performed are not rolled back.]", call.TimeoutMillis)
	}
	result := textResult(call.InvocationID, note)
	result.Error = true
	code := "CANCELLED"
	if outcome == "TIMED_OUT" {
		code = "TIMEOUT"
	}
	result.Details = mustJSON(map[string]any{"code": code, "process": map[string]string{"outcome": outcome}})
	return result, nil
}
