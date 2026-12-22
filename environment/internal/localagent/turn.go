package localagent

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	startupBudget = 60 * time.Second
	disposeBudget = 20 * time.Second
	scopeBudget   = 15 * time.Second
	maxFrameBytes = 8 << 20
)

type Event struct {
	Raw             json.RawMessage `json:"-"`
	Type            string          `json:"type"`
	StreamEpoch     string          `json:"streamEpoch"`
	Seq             uint64          `json:"seq"`
	NativeSessionID string          `json:"nativeSessionId,omitempty"`
	Capabilities    Capabilities    `json:"capabilities,omitempty"`
	Outcome         json.RawMessage `json:"outcome,omitempty"`
	RequestID       string          `json:"requestId,omitempty"`
	Question        json.RawMessage `json:"question,omitempty"`
	Code            string          `json:"code,omitempty"`
	Message         string          `json:"message,omitempty"`
}

type ControlResult struct {
	Kind   string `json:"kind"`
	Code   string `json:"code,omitempty"`
	Reason string `json:"reason,omitempty"`
}

type QuestionAnswer struct {
	Kind    string                `json:"kind"`
	Answers map[string]AnswerItem `json:"answers,omitempty"`
	Reason  string                `json:"reason,omitempty"`
}

type AnswerItem struct {
	Selected []string `json:"selected,omitempty"`
	Text     *string  `json:"text,omitempty"`
}

type command struct {
	JobID       string          `json:"jobId,omitempty"`
	Type        string          `json:"type"`
	ID          uint64          `json:"id"`
	StreamEpoch string          `json:"streamEpoch,omitempty"`
	Plan        json.RawMessage `json:"plan,omitempty"`
	Input       string          `json:"input,omitempty"`
	RequestID   string          `json:"requestId,omitempty"`
	Answer      *QuestionAnswer `json:"answer,omitempty"`
}

// ScopeExit is produced by the supervisor, not by OAR. A report with Confirmed
// false must not be treated as a clean exit, even if the logical turn ended.
type ScopeExit struct {
	Confirmed bool
	Status    native.ProcessExit
	Err       error
}

type State struct {
	StreamEpoch     string
	NativeSessionID string
	Capabilities    Capabilities
	Terminal        *Event
	Scope           *ScopeExit
}

// Turn is a stable reference to the originally admitted operation. A repeated
// start does not replace the observer, start a process or send another input.
type Turn struct {
	fingerprint [sha256.Size]byte
	handle      [sha256.Size]byte
	mu          sync.Mutex
	state       State
	ready       chan struct{}
	logicalDone chan struct{}
	exitDone    chan struct{}
	outbound    chan []byte
	pending     map[uint64]chan ControlResult
	nextID      uint64
}

func newTurn(fingerprint, handle [sha256.Size]byte) *Turn {
	return &Turn{
		fingerprint: fingerprint, handle: handle, state: State{StreamEpoch: rand.Text()},
		ready: make(chan struct{}), logicalDone: make(chan struct{}), exitDone: make(chan struct{}),
		outbound: make(chan []byte), pending: make(map[uint64]chan ControlResult), nextID: 1,
	}
}

func (t *Turn) StreamEpoch() string { return t.state.StreamEpoch }

// LogicalDone closes when the execution handle is invalidated. ExitDone
// closes separately, once the supervisor reports either proof or uncertainty.
func (t *Turn) LogicalDone() <-chan struct{} { return t.logicalDone }
func (t *Turn) ExitDone() <-chan struct{}    { return t.exitDone }

func (t *Turn) Snapshot() State {
	t.mu.Lock()
	defer t.mu.Unlock()
	state := t.state
	if state.Terminal != nil {
		terminal := *state.Terminal
		terminal.Outcome = append(json.RawMessage(nil), terminal.Outcome...)
		state.Terminal = &terminal
	}
	if state.Scope != nil {
		scope := *state.Scope
		if scope.Status.Code != nil {
			code := *scope.Status.Code
			scope.Status.Code = &code
		}
		if scope.Status.Signal != nil {
			signal := *scope.Status.Signal
			scope.Status.Signal = &signal
		}
		state.Scope = &scope
	}
	return state
}

// HandleValid only checks this turn's bearer and lifetime. It is not an IPC or
// authorization service; the caller still authorizes each operation.
func (t *Turn) HandleValid(handle string) bool {
	hash := sha256.Sum256([]byte(handle))
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.state.Terminal == nil && subtle.ConstantTimeCompare(hash[:], t.handle[:]) == 1
}

func (t *Turn) end(event Event) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.state.Terminal != nil {
		return
	}
	t.handle = [sha256.Size]byte{}
	event.Outcome = append(json.RawMessage(nil), event.Outcome...)
	t.state.Terminal = &event
	close(t.logicalDone)
}

func (t *Turn) settle(exit ScopeExit) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.state.Scope = &exit
	close(t.exitDone)
}

func (t *Turn) control(ctx context.Context, cmd command) (ControlResult, error) {
	select {
	case <-ctx.Done():
		return ControlResult{}, ctx.Err()
	case <-t.logicalDone:
		return ControlResult{}, ErrNotActive
	case <-t.ready:
	}
	t.mu.Lock()
	if t.state.Terminal != nil {
		t.mu.Unlock()
		return ControlResult{}, ErrNotActive
	}
	if cmd.Type == "stop_job" && !t.state.Capabilities.StopJob || cmd.Type == "steer" && !t.state.Capabilities.Steer || cmd.Type == "answer" && !t.state.Capabilities.Answer {
		t.mu.Unlock()
		return ControlResult{}, ErrUnsupported
	}
	t.nextID++
	cmd.ID = t.nextID
	reply := make(chan ControlResult, 1)
	t.pending[cmd.ID] = reply
	t.mu.Unlock()
	defer func() {
		t.mu.Lock()
		delete(t.pending, cmd.ID)
		t.mu.Unlock()
	}()

	line, err := encode(cmd)
	if err != nil {
		return ControlResult{}, err
	}
	select {
	case <-ctx.Done():
		return ControlResult{}, ctx.Err()
	case <-t.logicalDone:
		return ControlResult{}, ErrNotActive
	case t.outbound <- line:
	}
	// Once dispatched, an abort may be acknowledged after the logical end.
	select {
	case outcome := <-reply:
		return outcome, nil
	case <-ctx.Done():
		return ControlResult{}, ctx.Err()
	case <-t.exitDone:
		select {
		case outcome := <-reply:
			return outcome, nil
		default:
			return ControlResult{}, errors.New("bridge exited without a control result")
		}
	}
}

func encode(cmd command) ([]byte, error) {
	line, err := json.Marshal(cmd)
	if len(line) >= maxFrameBytes {
		return nil, errors.New("oversized bridge command")
	}
	return append(line, '\n'), err
}

func (t *Turn) run(process native.ManagedProcess, start command, observe func(Event)) {
	read := make(chan error, 1)
	write := make(chan error, 1)
	stopWriter := make(chan struct{})
	go func() { read <- t.read(process.Stdout(), observe) }()
	go t.write(process.Stdin(), start, stopWriter, write)
	go io.Copy(io.Discard, process.Stderr())

	startup := time.NewTimer(startupBudget)
	defer startup.Stop()
	ready, logical := t.ready, t.logicalDone
	var disposal *time.Timer
	var disposalDeadline <-chan time.Time
	var err, writeErr error
	var drained bool
loop:
	for {
		select {
		case err = <-read:
			drained = true
			break loop
		case writeErr = <-write:
			// A bridge can close stdin at logical end before we drain its
			// terminal frame and in-flight control replies from stdout.
			_ = process.Stdin().Close()
			if disposal == nil {
				disposal = time.NewTimer(disposeBudget)
				disposalDeadline = disposal.C
			}
		case <-startup.C:
			err = errors.New("bridge session startup timed out")
			break loop
		case <-ready:
			startup.Stop()
			ready = nil
		case <-logical:
			startup.Stop()
			logical = nil
			if disposal == nil {
				disposal = time.NewTimer(disposeBudget)
				disposalDeadline = disposal.C
			}
		case <-disposalDeadline:
			err = errors.New("bridge did not exit after logical completion")
			break loop
		}
	}
	if disposal != nil {
		disposal.Stop()
	}
	code, failure := "runtime_exited", "bridge exited without a terminal event"
	if errors.Is(err, errBridgeProtocol) {
		code = "local_protocol_error"
	}
	if failureErr := errors.Join(err, writeErr); failureErr != nil {
		failure = failureErr.Error()
	}
	t.end(failedEvent(t.StreamEpoch(), code, failure))
	close(stopWriter)
	_ = process.Stdin().Close()
	ctx, cancel := context.WithTimeout(context.Background(), scopeBudget)
	defer cancel()
	exit := settle(process, ctx, err != nil)
	_ = process.Stdout().Close()
	_ = process.Stderr().Close()
	if !drained {
		<-read
	}
	t.settle(exit)
}

func (t *Turn) write(stdin io.Writer, start command, stop <-chan struct{}, failed chan<- error) {
	line, err := encode(start)
	for err == nil {
		if _, err = stdin.Write(line); err != nil {
			break
		}
		select {
		case <-stop:
			return
		case line = <-t.outbound:
		}
	}
	failed <- fmt.Errorf("cannot write bridge command: %w", err)
}

var errBridgeProtocol = errors.New("bridge protocol violation")

func (t *Turn) read(stdout io.Reader, observe func(Event)) error {
	scanner := bufio.NewScanner(stdout)
	scanner.Buffer(make([]byte, 4096), maxFrameBytes)
	var seq uint64
	for scanner.Scan() {
		var frame struct {
			Event
			ID uint64 `json:"id"`
		}
		if err := json.Unmarshal(scanner.Bytes(), &frame); err != nil {
			return fmt.Errorf("%w: invalid bridge frame", errBridgeProtocol)
		}
		if frame.Type == "result" {
			if frame.ID == 0 {
				return fmt.Errorf("%w: invalid bridge control result ID", errBridgeProtocol)
			}
			var outcome ControlResult
			if err := json.Unmarshal(frame.Outcome, &outcome); err != nil {
				// A correlated frame without a usable outcome is not proof of delivery.
				outcome = ControlResult{}
			}
			t.mu.Lock()
			if waiter := t.pending[frame.ID]; waiter != nil {
				delete(t.pending, frame.ID)
				waiter <- outcome
			}
			t.mu.Unlock()
			continue
		}
		if frame.StreamEpoch != t.StreamEpoch() || frame.Seq != seq+1 {
			return fmt.Errorf("%w: invalid bridge stream cursor", errBridgeProtocol)
		}
		// A native program that never opened a session ends the run without a session frame.
		if seq == 0 && frame.Type != "session" && frame.Type != "ended" {
			return fmt.Errorf("%w: session must be first", errBridgeProtocol)
		}
		frame.Raw = append(json.RawMessage(nil), scanner.Bytes()...)
		seq = frame.Seq
		switch frame.Type {
		case "session":
			t.mu.Lock()
			if seq != 1 || frame.NativeSessionID == "" || t.state.Terminal != nil {
				t.mu.Unlock()
				return fmt.Errorf("%w: invalid bridge session frame", errBridgeProtocol)
			}
			t.state.NativeSessionID, t.state.Capabilities = frame.NativeSessionID, frame.Capabilities
			close(t.ready)
			t.mu.Unlock()
		case "ended":
			t.end(frame.Event)
		case "text", "thinking", "tool", "step", "job", "input", "waiting", "resumed", "compaction", "question":
		default:
			return fmt.Errorf("%w: unknown bridge event type", errBridgeProtocol)
		}
		if observe != nil {
			observe(frame.Event)
		}
	}
	if errors.Is(scanner.Err(), bufio.ErrTooLong) {
		return fmt.Errorf("%w: oversized bridge frame", errBridgeProtocol)
	}
	return scanner.Err()
}

func settle(process native.ManagedProcess, ctx context.Context, force bool) ScopeExit {
	var err error
	if !force {
		var status native.ProcessExit
		status, err = process.Wait(ctx)
		if err == nil {
			return ScopeExit{Confirmed: true, Status: status}
		}
	}
	termination, cancel := context.WithTimeout(context.Background(), scopeBudget)
	defer cancel()
	termErr := process.Terminate(termination, time.Second)
	return ScopeExit{Confirmed: termErr == nil, Err: errors.Join(err, termErr)}
}

func (e Event) MarshalJSON() ([]byte, error) {
	if e.Raw != nil {
		return e.Raw, nil
	}
	type plain Event
	return json.Marshal(plain(e))
}
func failedEvent(epoch, code, message string) Event {
	outcome, _ := json.Marshal(struct {
		Kind    string `json:"kind"`
		Code    string `json:"code"`
		Message string `json:"message"`
	}{"failed", code, message})
	return Event{Type: "ended", StreamEpoch: epoch, Outcome: outcome}
}
