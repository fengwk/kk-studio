package runtime

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// CapabilityCall is one protocol invocation. Arguments contains the original JSON object;
// output limits belong to each INVOKE rather than to mutable session settings.
type CapabilityCall struct {
	InvocationID   string
	CapabilityID   string
	Arguments      json.RawMessage
	TimeoutMillis  int64
	MaxOutputBytes int64
	ImageInputTier ImageInputTier
	ExpectedFile   *ExpectedFile
	Execution      ExecutionIdentity
}

// ImageInputTier is the image scaling tier carried by each INVOKE; it selects the box that
// local images are scaled into before they leave the daemon.
type ExecutionIdentity struct {
	ExecutionID string
	TurnID      string
	CWD         string
}

type ImageInputTier string

const (
	ImageInputTierP720     ImageInputTier = "P720"
	ImageInputTierP1080    ImageInputTier = "P1080"
	ImageInputTierOriginal ImageInputTier = "ORIGINAL"
)

// ExpectedFile identifies a user-approved file snapshot for a write or edit.
type ExpectedFile struct {
	Path   string
	SHA256 string
}

// ResultContent is one model-visible result item. Exactly one payload form is used.
type ResultContent struct {
	Type      string
	Text      string
	JSON      json.RawMessage
	Bytes     []byte
	MediaType string
	Name      *string
	UploadID  string
	Size      int64
	SHA256    string
	Preview   string
}

// CapabilityResult is the terminal or progress payload for an invocation.
type CapabilityResult struct {
	CallID   string
	Error    bool
	Details  json.RawMessage
	Contents []ResultContent
}

// ResourceUploader converts binary result contents to server-managed resource references.
type ResourceUploader interface {
	Upload(ctx context.Context, invocationID string, content ResultContent) (ResultContent, error)
}

// ResourceUploadError carries an explicit cleanup fact across the uploader boundary. Cause is
// retained for local inspection but is deliberately excluded from Error to avoid leaking tickets.
type ResourceUploadError struct {
	Stage            string
	Category         string
	CleanupConfirmed bool
	Cause            error
}

func (e *ResourceUploadError) Error() string {
	if e.Category == "ticket-failed" {
		return "resource upload ticket failed"
	}
	return fmt.Sprintf("resource upload failed during %s (%s); cleanupConfirmed=%t", e.Stage, e.Category, e.CleanupConfirmed)
}

func (e *ResourceUploadError) Unwrap() error { return e.Cause }

// Progress reports a non-terminal capability result to runtime.
type Progress func(CapabilityResult) error

// CapabilityContext supplies cancellation and shared runtime services to an executor.
type CapabilityContext struct {
	Config               config.DaemonConfig
	Processes            native.Supervisor
	Resources            ResourceUploader
	Progress             Progress
	FileChanged          func(string)
	ConfirmExecutionExit func()
	Execution            ExecutionIdentity
	ExecutionRegistry    *executionipc.Registry
	ExecutionIPCAddress  string
	CLIExecutable        string
}

// CapabilityExecutor is implemented by coding, LSP, and IDE capability providers.
type CapabilityExecutor func(context.Context, CapabilityCall, CapabilityContext) (CapabilityResult, error)

// CapabilityProvider exposes the capability map owned by a feature package.
type CapabilityProvider interface {
	Capabilities() map[string]CapabilityExecutor
}

// IDEService handles protocol IDE commands and grant-backed view leases without coupling runtime to the IDE package.
type IDEService interface {
	HandleCommand(context.Context, *protocol.IdeCommand) *protocol.IdeResult
	ApplyLease(string, uint64)
	HasActiveViews() bool
}

// IDEUpdateAdmission exposes the IDE service's state that can block managed updates.
type IDEUpdateAdmission interface {
	CanStartUpdate() bool
}

// Connection keeps management independent of negotiated business traffic.
type Connection interface {
	ReceiveManagement(context.Context) (*protocol.Envelope, error)
	SendManagement(context.Context, *protocol.Envelope) error
	ReceiveBusiness(context.Context) (*protocol.Envelope, error)
	SendBusiness(context.Context, *protocol.Envelope) error
	// Negotiated closes only after Applied has been sent on this connection.
	Negotiated() <-chan struct{}
	CapabilityEnabled(string) bool
	// Only the call that performs the close reports a close failure.
	// Calls on an already closed connection return an error matching net.ErrClosed.
	Close() error
}

// IDELeaseHandlerConnection lets Runtime install its lease sink before it starts receiving control updates.
type IDELeaseHandlerConnection interface {
	SetIDELeaseHandler(func(view string, epoch uint64))
}

// ControlObserver receives transport-level events that are not control frames. Transport reports
// them for the attempt it was dialed with; the runtime owns generation retirement.
type ControlObserver interface {
	NotifyGoaway(code uint32)
}

// ConnectionFactory owns control-channel connection attempts; Runtime applies retry and generation
// policy and hands each attempt its own observer.
type ConnectionFactory interface {
	Connect(context.Context, ControlObserver) (Connection, error)
}

var (
	ErrForbiddenInboundFrame = errors.New("forbidden inbound frame")
	ErrRuntimeFatal          = errors.New("runtime entered a fatal state")
)
var ErrRegistrationRejected = errors.New("daemon registration rejected")
