// Package localagent hosts isolated native CLI turns. Logical completion and
// handle invalidation are independent of native process-scope settlement.
package localagent

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

var (
	ErrPlanConflict = errors.New("turn ID was already accepted with a different plan")
	ErrNotActive    = errors.New("local turn is not active")
	ErrUnsupported  = errors.New("local turn does not expose this control")
)

// LocalRuntimeHost owns per-turn state within this Daemon instance. The caller
// supplies authorization, unique high-entropy handles, and durable admission across restarts.
// Observe runs in stream order on the reader; it must return promptly and must
// not synchronously wait for further bridge messages (including control replies).
type LocalRuntimeHost interface {
	Probe(ctx context.Context, runtime string) (ProbeResult, error)
	ListModels(ctx context.Context, runtime, cwd string) (*p.LocalModelList, error)
	Inventory(ctx context.Context, runtime, cwd, kind string) (*p.LocalInventoryResult, error)
	// Context bounds native admission, not the lifetime of an admitted turn.
	// After reservation, launch failures are observable in the returned Turn.
	StartTurn(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error)
	Abort(ctx context.Context, runID int64) (ControlResult, error)
	Answer(ctx context.Context, runID int64, requestID string, answer QuestionAnswer) (ControlResult, error)
	Steer(ctx context.Context, runID int64, requestID, input string) (ControlResult, error)
	StopJob(ctx context.Context, runID int64, jobID string) (ControlResult, error)
	Approve(ctx context.Context, runID int64, approvalID, decision, reason string) (ControlResult, error)
	// Compact starts an isolated, idle operation against an existing native session.
	Compact(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error)
}

type Plan struct {
	RunID              int64    `json:"runId,string"`
	Runtime            string   `json:"runtime"`
	Cwd                string   `json:"cwd"`
	Input              string   `json:"input,omitempty"`
	NativeSessionID    string   `json:"nativeSessionId,omitempty"`
	FreshSessionPrefix string   `json:"freshSessionPrefix,omitempty"`
	Model              string   `json:"model,omitempty"`
	Effort             string   `json:"effort,omitempty"`
	NativeAgent        string   `json:"nativeAgent,omitempty"`
	LaunchArgs         []string `json:"launchArgs,omitempty"`
	AppendSystemPrompt string   `json:"appendSystemPrompt,omitempty"`
	Approvals          bool     `json:"approvals,omitempty"`
	IPCAddr            string   `json:"-"`
	ExecutionHandle    string   `json:"-"`
}

type Capabilities struct {
	StopJob bool `json:"stopJob"`
	Answer  bool `json:"answer"`
	Approve bool `json:"approve"`
	Steer   bool `json:"steer"`
}

type ProbeResult struct {
	Runtime   string `json:"runtime"`
	Installed bool   `json:"installed"`
	Supported bool   `json:"supported"`
	Version   string `json:"version"`
	// Probe facts are version-based estimates. Per-session controls depend on
	// the opened session; in particular, OpenCode v2 steer needs a handshake.
	Capabilities struct {
		Answer      bool   `json:"answer"`
		Steer       string `json:"steer"`
		Compact     bool   `json:"compact"`
		NativeAgent bool   `json:"nativeAgent"`
		// PermissionMode is absent when the CLI is not installed.
		PermissionMode *string `json:"permissionMode,omitempty"`
	} `json:"capabilities"`
}

type host struct {
	SessionEnvironment func() map[string]string
	processes          native.Supervisor
	node               string
	bundle             string
	cliDir             string
	loginPath          func() string
	mu                 sync.Mutex
	turns              map[int64]*Turn
}

// New uses the Daemon's process supervisor; its owner is responsible for closing it.
// Node, bundle and the directory containing kk-cli must be absolute paths.
// loginPath returns the currently applied Bash login PATH for each new bridge.
func New(processes native.Supervisor, node, bundle, cliDir string, loginPath func() string) (*host, error) {
	if processes == nil || !filepath.IsAbs(node) || !filepath.IsAbs(bundle) || !filepath.IsAbs(cliDir) {
		return nil, errors.New("local host requires a supervisor and absolute Node, bundle and kk-cli directory paths")
	}
	if loginPath == nil {
		return nil, errors.New("local host requires a login PATH source")
	}
	return &host{processes: processes, node: node, bundle: bundle, cliDir: cliDir, loginPath: loginPath, turns: make(map[int64]*Turn)}, nil
}

func (h *host) spec(args ...string) native.ProcessSpec {
	path := h.cliDir
	if loginPath := h.loginPath(); loginPath != "" {
		path += string(os.PathListSeparator) + loginPath
	}
	// Discover from the same cwd for every operation. The adapter gets the
	// authorized working directory for this execution separately in the plan.
	return native.ProcessSpec{
		Executable:               h.node,
		Args:                     append([]string{h.bundle}, args...),
		Directory:                filepath.Dir(h.bundle),
		Env:                      []string{"PATH=" + path},
		TrackDetachedDescendants: true, // OAR can start an owned process group even during installation checks.
	}
}

type modelListResponse struct {
	Kind   string           `json:"kind"`
	Models []modelListEntry `json:"models"`
	Detail string           `json:"detail"`
}

type modelListEntry struct {
	ID             string   `json:"id"`
	DisplayName    string   `json:"displayName"`
	ProviderID     string   `json:"providerId"`
	ProviderName   string   `json:"providerName"`
	EffortLevels   []string `json:"effortLevels"`
	DefaultEffort  string   `json:"defaultEffort"`
	IsDefault      bool     `json:"isDefault"`
	DisabledReason string   `json:"disabledReason"`
}

func runOneShot(ctx context.Context, process native.ManagedProcess, maxBytes int64, oversizedMessage string) ([]byte, ScopeExit, error) {
	_ = process.Stdin().Close()
	stderrDone := make(chan struct{})
	go func() {
		defer close(stderrDone)
		defer func() {
			if recovered := recover(); recovered != nil {
				slog.Error("Local one-shot stderr drainer panicked", "panic", recovered)
			}
		}()
		_, _ = io.Copy(io.Discard, process.Stderr())
	}()
	type readResult struct {
		data []byte
		err  error
	}
	read := make(chan readResult, 1)
	go func() {
		defer func() {
			if recovered := recover(); recovered != nil {
				slog.Error("Local one-shot stdout reader panicked", "panic", recovered)
				read <- readResult{err: fmt.Errorf("local bridge reader panicked: %v", recovered)}
			}
		}()
		data, err := io.ReadAll(io.LimitReader(process.Stdout(), maxBytes+1))
		read <- readResult{data: data, err: err}
	}()
	var response readResult
	readDone := false
	select {
	case response = <-read:
		readDone = true
		if int64(len(response.data)) > maxBytes {
			response.err = errors.New(oversizedMessage)
		}
	case <-ctx.Done():
		response.err = ctx.Err()
	}
	force := response.err != nil
	if force {
		_ = process.Stdout().Close()
		_ = process.Stderr().Close()
	}
	exit := settle(process, ctx, force)
	_ = process.Stdout().Close()
	_ = process.Stderr().Close()
	if !readDone {
		<-read
	}
	<-stderrDone
	return response.data, exit, errors.Join(response.err, exit.Err)
}

func (h *host) ListModels(ctx context.Context, runtime, cwd string) (*p.LocalModelList, error) {
	if !runtimeName(runtime) || !filepath.IsAbs(cwd) {
		return &p.LocalModelList{Kind: p.LocalModelList_UNSUPPORTED, Detail: "unsupported LocalAgent runtime or working directory"}, nil
	}
	ctx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	process, err := h.processes.Start(ctx, h.spec("--list-models", runtime, cwd))
	if err != nil {
		return nil, err
	}
	data, exit, err := runOneShot(ctx, process, 128*1024, "oversized local model list response")
	if err != nil {
		return nil, err
	}
	if exit.Status.Code == nil || *exit.Status.Code != 0 {
		return nil, errors.New("local model list did not complete successfully")
	}
	var decoded modelListResponse
	if err := json.Unmarshal(data, &decoded); err != nil {
		return nil, errors.New("invalid local model list response")
	}
	result := &p.LocalModelList{Detail: decoded.Detail}
	switch decoded.Kind {
	case "OK":
		result.Kind = p.LocalModelList_OK
		for _, model := range decoded.Models {
			result.Models = append(result.Models, &p.LocalModel{Id: model.ID, DisplayName: model.DisplayName, ProviderId: model.ProviderID, ProviderName: model.ProviderName, EffortLevels: model.EffortLevels, DefaultEffort: model.DefaultEffort, IsDefault: model.IsDefault, DisabledReason: model.DisabledReason})
		}
	case "UNAUTHENTICATED":
		result.Kind = p.LocalModelList_UNAUTHENTICATED
	case "UNSUPPORTED":
		result.Kind = p.LocalModelList_UNSUPPORTED
	default:
		return nil, errors.New("invalid local model list kind")
	}
	return result, nil
}

func (h *host) Probe(ctx context.Context, runtime string) (ProbeResult, error) {
	if runtime == "" {
		return ProbeResult{}, errors.New("runtime is required")
	}
	ctx, cancel := context.WithTimeout(ctx, runtimeProbeTimeout)
	defer cancel()
	process, err := h.processes.Start(ctx, h.spec("--probe", runtime))
	if err != nil {
		return ProbeResult{}, err
	}
	data, exit, err := runOneShot(ctx, process, 8192, "oversized local CLI probe response")
	if err != nil {
		return ProbeResult{}, err
	}
	if exit.Status.Code == nil || *exit.Status.Code != 0 {
		return ProbeResult{}, errors.New("local CLI installation probe did not complete successfully")
	}
	var probe ProbeResult
	if err := json.Unmarshal(data, &probe); err != nil || probe.Runtime != runtime {
		return ProbeResult{}, errors.New("invalid local CLI probe response")
	}
	return probe, nil
}

func (h *host) StartTurn(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error) {
	return h.start(ctx, "start", plan, observe)
}

func (h *host) Compact(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error) {
	return h.start(ctx, "compact", plan, observe)
}

func (h *host) start(ctx context.Context, operation string, plan Plan, observe func(Event)) (*Turn, error) {
	if plan.RunID <= 0 {
		return nil, errors.New("turn ID is required")
	}
	body, err := json.Marshal(plan)
	if err != nil {
		return nil, err
	}
	frozen, err := json.Marshal([]string{operation, string(body), plan.IPCAddr, plan.ExecutionHandle})
	if err != nil {
		return nil, err
	}
	fingerprint := sha256.Sum256(frozen)
	turn, created, err := h.reserve(ctx, plan, operation, fingerprint)
	if err != nil || !created {
		return turn, err
	}

	spec := h.spec()
	spec.Env = append(spec.Env, "KK_IPC_ADDR="+plan.IPCAddr, "KK_EXECUTION_HANDLE="+plan.ExecutionHandle)
	process, err := h.processes.Start(ctx, spec)
	if err != nil {
		turn.end(failedEvent(turn.StreamEpoch(), "launch_failed", "could not launch the local bridge"))
		turn.settle(ScopeExit{Confirmed: !errors.Is(err, native.ErrScopeNotConverged), Err: err})
		return turn, nil
	}
	start := command{Type: operation, ID: 1, StreamEpoch: turn.StreamEpoch(), Plan: body}
	if h.SessionEnvironment != nil {
		start.SessionEnv = h.SessionEnvironment()
	}
	go turn.run(process, start, observe)
	return turn, nil
}

func (h *host) reserve(ctx context.Context, plan Plan, operation string, fingerprint [sha256.Size]byte) (*Turn, bool, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if turn := h.turns[plan.RunID]; turn != nil {
		if turn.fingerprint != fingerprint {
			return nil, false, ErrPlanConflict
		}
		return turn, false, nil
	}
	if err := ctx.Err(); err != nil {
		return nil, false, err
	}
	if !filepath.IsAbs(plan.Cwd) || plan.Runtime == "" || plan.IPCAddr == "" || plan.ExecutionHandle == "" {
		return nil, false, errors.New("runtime, absolute cwd, IPC address and execution handle are required")
	}
	if operation == "compact" && (plan.NativeSessionID == "" || plan.Input != "") {
		return nil, false, errors.New("compact requires a saved native session ID and no input")
	}
	if operation == "start" && plan.Input == "" {
		return nil, false, errors.New("input is required")
	}
	turn := newTurn(fingerprint)
	h.turns[plan.RunID] = turn
	return turn, true, nil
}

func (h *host) releaseTurn(id int64) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.turns, id)
}

func (h *host) Abort(ctx context.Context, runID int64) (ControlResult, error) {
	return h.control(ctx, runID, command{Type: "abort"})
}

func (a QuestionAnswer) validKind() bool {
	return a.Kind == "answered" || a.Kind == "declined"
}

func (h *host) Answer(ctx context.Context, runID int64, requestID string, answer QuestionAnswer) (ControlResult, error) {
	if requestID == "" || !answer.validKind() {
		return ControlResult{}, errors.New("invalid question answer")
	}
	return h.control(ctx, runID, command{Type: "answer", RequestID: requestID, Answer: &answer})
}

func (h *host) Steer(ctx context.Context, runID int64, requestID, input string) (ControlResult, error) {
	if input == "" {
		return ControlResult{}, errors.New("steer input is required")
	}
	return h.control(ctx, runID, command{Type: "steer", RequestID: requestID, Input: input})
}

func (h *host) control(ctx context.Context, runID int64, cmd command) (ControlResult, error) {
	h.mu.Lock()
	turn := h.turns[runID]
	h.mu.Unlock()
	if turn == nil {
		return ControlResult{}, fmt.Errorf("unknown local turn: %w", ErrNotActive)
	}
	return turn.control(ctx, cmd)
}

func (h *host) StopJob(ctx context.Context, runID int64, jobID string) (ControlResult, error) {
	return h.control(ctx, runID, command{Type: "stop_job", JobID: jobID})
}

func (h *host) Approve(ctx context.Context, runID int64, approvalID, decision, reason string) (ControlResult, error) {
	return h.control(ctx, runID, command{Type: "approve", RequestID: approvalID, Decision: decision, Reason: reason})
}
