package capability

import (
	"context"
	"errors"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const controlStreamTimeout = 10 * time.Second

// ErrUnavailable means the negotiated capability set does not admit an operation.
var ErrUnavailable = errors.New("capability is not available on this connection")

type Registration struct {
	Name          string
	Version       int32
	RuntimeBuild  string
	Tool          bool
	StudioStreams map[string]StudioStream
	PeerStreams   map[string]PeerStream
	Messages      []protocol.MessageType
	Operations    []string
	Receipts      []protocol.EnvOperationKey_Kind
	Configure     func(context.Context, int64, []byte) (code, field string)
	Receive       map[protocol.MessageType]MessageHandler
}

type StudioStream struct {
	Priority uint8
	Serve    func(context.Context, *mux.Stream)
}

type PeerStream struct {
	Serve func(context.Context, *mux.Stream, string, uint64, []byte, []byte)
	Admit func(string, []byte) bool
}

type MessageHandler func(context.Context, *protocol.Envelope) error

type Host struct {
	registrations map[string]Registration
	studioStreams map[string]StudioStream
	studioOwners  map[string]string
	peerStreams   map[string]PeerStream
	peerOwners    map[string]string
	catalog       *protocol.CapabilityCatalog

	mu           sync.RWMutex
	writeMu      contextMutex
	writeTimeout time.Duration
	attempted    bool
	negotiated   chan struct{}
	selected     map[string]bool
	stream       *mux.Stream
	isFoundation func(protocol.MessageType) bool
}

type contextMutex struct {
	once sync.Once
	ch   chan struct{}
}

func (m *contextMutex) init() {
	m.once.Do(func() {
		m.ch = make(chan struct{}, 1)
		m.ch <- struct{}{}
	})
}

func (m *contextMutex) lockContext(ctx, lifeCtx context.Context) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if lifeCtx != nil {
		if err := lifeCtx.Err(); err != nil {
			return err
		}
	}
	m.init()
	var lifeDone <-chan struct{}
	if lifeCtx != nil {
		lifeDone = lifeCtx.Done()
	}
	select {
	case <-m.ch:
		if err := ctx.Err(); err != nil {
			m.ch <- struct{}{}
			return err
		}
		if lifeCtx != nil {
			if err := lifeCtx.Err(); err != nil {
				m.ch <- struct{}{}
				return err
			}
		}
		return nil
	case <-ctx.Done():
		return ctx.Err()
	case <-lifeDone:
		return lifeCtx.Err()
	}
}

func (m *contextMutex) lock() {
	m.init()
	<-m.ch
}

func (m *contextMutex) unlock() {
	m.ch <- struct{}{}
}

func cancelStreamOnContext(ctx context.Context, stream *mux.Stream) func() {
	finished := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(finished)
		_ = stream.Reset(mux.Cancel)
	})
	return sync.OnceFunc(func() {
		if !stop() {
			<-finished
		}
	})
}

func (h *Host) streamWriteTimeout() time.Duration {
	if h.writeTimeout > 0 {
		return h.writeTimeout
	}
	return controlStreamTimeout
}

// NewHost validates capability declarations and prepares the deterministic handshake catalog.
func NewHost(registrations []Registration) (*Host, error) {
	h := &Host{
		registrations: make(map[string]Registration, len(registrations)),
		studioStreams: make(map[string]StudioStream),
		studioOwners:  make(map[string]string),
		peerStreams:   make(map[string]PeerStream),
		peerOwners:    make(map[string]string),
		negotiated:    make(chan struct{}),
		catalog:       &protocol.CapabilityCatalog{},
	}
	for _, registration := range registrations {
		_, duplicate := h.registrations[registration.Name]
		if registration.Name == "" || strings.TrimSpace(registration.Name) != registration.Name ||
			registration.Version <= 0 || duplicate {
			return nil, errors.New("invalid capability declaration")
		}
		registration = cloneRegistration(registration)
		h.registrations[registration.Name] = registration
		descriptor := &protocol.CapabilityDescriptor{Name: registration.Name, Version: uint32(registration.Version)}
		if registration.RuntimeBuild != "" {
			descriptor.RuntimeBuild = proto.String(registration.RuntimeBuild)
		}
		h.catalog.Entries = append(h.catalog.Entries, descriptor)
		for kind, handler := range registration.StudioStreams {
			if kind == "" || kind == "capabilities" || handler.Serve == nil || h.studioStreams[kind].Serve != nil {
				return nil, errors.New("invalid or duplicate Studio stream declaration")
			}
			h.studioStreams[kind], h.studioOwners[kind] = handler, registration.Name
		}
		for kind, handler := range registration.PeerStreams {
			if kind == "" || handler.Serve == nil || h.peerStreams[kind].Serve != nil {
				return nil, errors.New("invalid or duplicate peer stream declaration")
			}
			h.peerStreams[kind], h.peerOwners[kind] = handler, registration.Name
		}
		for _, message := range registration.Messages {
			if message <= protocol.MessageType_MESSAGE_TYPE_UNSPECIFIED {
				return nil, errors.New("invalid capability message declaration")
			}
		}
		for _, operation := range registration.Operations {
			if strings.TrimSpace(operation) == "" || strings.TrimSpace(operation) != operation {
				return nil, errors.New("invalid capability operation declaration")
			}
		}
		for _, receipt := range registration.Receipts {
			if receipt <= protocol.EnvOperationKey_KIND_UNSPECIFIED {
				return nil, errors.New("invalid capability receipt declaration")
			}
		}
		for message, handler := range registration.Receive {
			if message <= protocol.MessageType_MESSAGE_TYPE_UNSPECIFIED || handler == nil {
				return nil, errors.New("invalid capability receive handler")
			}
		}
	}
	slices.SortFunc(h.catalog.Entries, func(a, b *protocol.CapabilityDescriptor) int {
		return strings.Compare(a.GetName(), b.GetName())
	})
	return h, nil
}

func cloneRegistration(registration Registration) Registration {
	registration.StudioStreams = cloneMap(registration.StudioStreams)
	registration.PeerStreams = cloneMap(registration.PeerStreams)
	registration.Messages = slices.Clone(registration.Messages)
	registration.Operations = slices.Clone(registration.Operations)
	registration.Receipts = slices.Clone(registration.Receipts)
	registration.Receive = cloneMap(registration.Receive)
	return registration
}

func cloneMap[K comparable, V any](source map[K]V) map[K]V {
	if source == nil {
		return nil
	}
	result := make(map[K]V, len(source))
	for key, value := range source {
		result[key] = value
	}
	return result
}

// Negotiated closes after the peer selection has been applied.
func (h *Host) Negotiated() <-chan struct{} { return h.negotiated }

// Enabled reports whether the peer selected the named capability.
func (h *Host) Enabled(name string) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.selected[name] && h.stream.Context().Err() == nil
}

// PeerStream returns the registered peer handler only when its owning capability is enabled.
func (h *Host) PeerStream(kind string) (PeerStream, bool) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	stream, ok := h.peerStreams[kind]
	return stream, ok && h.selected[h.peerOwners[kind]] && h.stream.Context().Err() == nil
}

// Reset closes the active capability stream, if negotiation has started.
func (h *Host) Reset() {
	h.mu.RLock()
	stream := h.stream
	h.mu.RUnlock()
	if stream != nil {
		_ = stream.Reset(mux.Cancel)
	}
}

// Route dispatches one incoming stream. Stream handlers are forked so the caller can continue
// accepting streams without waiting for their lifetime.
func (h *Host) Route(ctx context.Context, stream *mux.Stream, environmentID string,
	isFoundation func(protocol.MessageType) bool,
	receive func(context.Context, *protocol.Envelope) error,
	reject func(context.Context, *protocol.Envelope) error) {
	if stream == nil {
		return
	}
	if stream.Type() == "capabilities" {
		h.mu.Lock()
		if h.attempted || stream.Priority() != 0 || len(stream.Params()) != 0 {
			h.mu.Unlock()
			_ = stream.Reset(mux.RefusedStream)
			return
		}
		h.attempted = true
		h.stream = stream
		h.isFoundation = isFoundation
		h.mu.Unlock()
		go h.serveCapabilities(ctx, stream, environmentID, isFoundation, receive, reject)
		return
	}
	studio, ok := h.studioStreams[stream.Type()]
	if !ok || stream.Priority() != studio.Priority || !h.Enabled(h.studioOwners[stream.Type()]) {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	go studio.Serve(ctx, stream)
}

func (h *Host) serveCapabilities(ctx context.Context, stream *mux.Stream, environmentID string,
	isFoundation func(protocol.MessageType) bool,
	receive func(context.Context, *protocol.Envelope) error,
	reject func(context.Context, *protocol.Envelope) error) {
	negotiationCtx, cancel := context.WithTimeout(ctx, controlStreamTimeout)
	defer cancel()
	stop := cancelStreamOnContext(negotiationCtx, stream)
	defer stop()
	if err := stream.Accept(nil); err != nil {
		return
	}
	if err := writeHandshake(stream, &protocol.CapabilityHandshake{Body: &protocol.CapabilityHandshake_Catalog{Catalog: h.catalog}}); err != nil {
		_ = stream.Reset(mux.ProtocolError)
		return
	}
	body, err := protocol.ReadFrame(stream)
	if err != nil {
		_ = stream.Reset(mux.ProtocolError)
		return
	}
	selection, err := protocol.DecodeCapabilitySelection(body)
	if err != nil {
		_ = stream.Reset(mux.ProtocolError)
		return
	}
	selected := make(map[string]bool, len(selection.GetEnabled()))
	for _, name := range selection.GetEnabled() {
		if _, ok := h.registrations[name]; !ok || selected[name] {
			_ = stream.Reset(mux.ProtocolError)
			return
		}
		selected[name] = true
	}
	h.mu.Lock()
	if err := writeHandshake(stream, &protocol.CapabilityHandshake{Body: &protocol.CapabilityHandshake_Applied{Applied: &protocol.CapabilitySelectionApplied{}}}); err != nil {
		h.mu.Unlock()
		_ = stream.Reset(mux.ProtocolError)
		return
	}
	stop()
	cancel()
	h.selected = selected
	h.mu.Unlock()
	close(h.negotiated)
	stopLife := cancelStreamOnContext(ctx, stream)
	defer stopLife()
	defer func() {
		h.mu.Lock()
		if h.stream == stream {
			h.selected = nil
			h.stream = nil
		}
		h.mu.Unlock()
		_ = stream.Reset(mux.Cancel)
	}()
	for {
		body, err = protocol.ReadFrame(stream)
		if err != nil {
			return
		}
		envelope, err := protocol.UnmarshalEnvelope(body)
		if err != nil || envelope.GetEnvironmentId() != environmentID ||
			(isFoundation != nil && isFoundation(envelope.GetMessageType())) {
			_ = stream.Reset(mux.ProtocolError)
			return
		}
		if envelope.GetMessageType() == protocol.MessageType_CAPABILITY_CONFIG {
			if err := h.configureCapability(stream.Context(), stream, environmentID, selected, envelope.GetCapabilityConfig()); err != nil {
				return
			}
			continue
		}
		if !h.allows(selected, envelope) {
			if reject == nil {
				_ = stream.Reset(mux.RefusedStream)
				return
			}
			rejectCtx, rejectCancel := context.WithTimeout(ctx, controlStreamTimeout)
			err = reject(rejectCtx, envelope)
			rejectCancel()
			if err != nil {
				return
			}
			continue
		}
		if err := h.dispatch(stream.Context(), selected, envelope, receive); err != nil {
			return
		}
	}
}

func (h *Host) configureCapability(ctx context.Context, stream *mux.Stream, environmentID string, selected map[string]bool, request *protocol.CapabilityConfig) error {
	registration, registered := h.registrations[request.GetCapability()]
	code, field := "CAPABILITY_UNAVAILABLE", ""
	if registered && selected[request.GetCapability()] && registration.Configure != nil {
		code, field = registration.Configure(ctx, request.GetVersion(), request.GetPayload())
	}
	result := &protocol.Envelope{
		MessageType:   protocol.MessageType_CAPABILITY_CONFIG_RESULT,
		EnvironmentId: proto.String(environmentID),
		Payload: &protocol.Envelope_CapabilityConfigResult{CapabilityConfigResult: &protocol.CapabilityConfigResult{
			Capability: request.GetCapability(),
			Version:    request.GetVersion(),
			Code:       code,
			Field:      field,
		}},
	}
	body, err := protocol.MarshalEnvelope(result)
	if err != nil {
		return err
	}
	return h.writeFrame(ctx, stream, body)
}

func (h *Host) dispatch(ctx context.Context, selected map[string]bool, envelope *protocol.Envelope,
	receive func(context.Context, *protocol.Envelope) error) error {
	for _, descriptor := range h.catalog.Entries {
		name := descriptor.GetName()
		if !selected[name] {
			continue
		}
		registration := h.registrations[name]
		if handler := registration.Receive[envelope.GetMessageType()]; handler != nil {
			return handler(ctx, envelope)
		}
	}
	if receive == nil {
		return errors.New("capability message has no receiver")
	}
	return receive(ctx, envelope)
}

func (h *Host) allows(selected map[string]bool, envelope *protocol.Envelope) bool {
	kind := envelope.GetMessageType()
	if kind == protocol.MessageType_EXECUTION_RESULT {
		return true
	}
	switch kind {
	case protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY:
		for _, operation := range envelope.GetEnvOperationReceiptQuery().GetOperations() {
			if !h.allowsReceipt(selected, operation.GetKind()) {
				return false
			}
		}
		return true
	case protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT:
		for _, receipt := range envelope.GetEnvOperationReceiptResult().GetReceipts() {
			if !h.allowsReceipt(selected, receipt.GetOperation().GetKind()) {
				return false
			}
		}
		return true
	case protocol.MessageType_EXECUTION_CALL:
		for name := range selected {
			if slices.Contains(h.registrations[name].Operations, envelope.GetExecutionCall().GetOperation()) {
				return true
			}
		}
		return false
	case protocol.MessageType_INVOKE:
		return selected[envelope.GetInvoke().GetCapabilityId()]
	case protocol.MessageType_STARTED, protocol.MessageType_PROGRESS, protocol.MessageType_COMPLETED,
		protocol.MessageType_FAILED, protocol.MessageType_CANCEL, protocol.MessageType_RECOVER,
		protocol.MessageType_CANCELLED, protocol.MessageType_RECOVER_NOT_FOUND,
		protocol.MessageType_EXECUTION_EXITED, protocol.MessageType_EXECUTION_EXIT_ACK,
		protocol.MessageType_RESOURCE_UPLOAD_REQUEST, protocol.MessageType_RESOURCE_UPLOAD_TICKET,
		protocol.MessageType_RESOURCE_UPLOAD_COMMIT:
		for name := range selected {
			if h.registrations[name].Tool {
				return true
			}
		}
		return false
	}
	for name := range selected {
		if slices.Contains(h.registrations[name].Messages, kind) {
			return true
		}
	}
	return false
}

func (h *Host) allowsReceipt(selected map[string]bool, kind protocol.EnvOperationKey_Kind) bool {
	for name := range selected {
		if slices.Contains(h.registrations[name].Receipts, kind) {
			return true
		}
	}
	return false
}

// Send writes a business envelope to the negotiated capability stream.
func (h *Host) Send(ctx context.Context, envelope *protocol.Envelope) error {
	body, err := protocol.MarshalEnvelope(envelope)
	if err != nil {
		return err
	}
	h.mu.RLock()
	stream, selected, isFoundation := h.stream, h.selected, h.isFoundation
	if stream == nil || selected == nil || stream.Context().Err() != nil ||
		(isFoundation != nil && isFoundation(envelope.GetMessageType())) || !h.allows(selected, envelope) {
		h.mu.RUnlock()
		return ErrUnavailable
	}
	if envelope.GetMessageType() == protocol.MessageType_EXECUTION_RESULT {
		// Results are responses from Studio and cannot be generated by the daemon.
		h.mu.RUnlock()
		return ErrUnavailable
	}
	h.mu.RUnlock()
	return h.writeFrame(ctx, stream, body)
}

// WaitWriters waits for any in-flight frame writer to finish after stream termination.
func (h *Host) WaitWriters() {
	h.writeMu.lock()
	h.writeMu.unlock()
}

func (h *Host) writeFrame(ctx context.Context, stream *mux.Stream, body []byte) error {
	streamCtx := stream.Context()
	// Stage 1: wait for write ownership under caller ctx without touching the shared stream.
	waitCtx, waitCancel := context.WithTimeout(ctx, h.streamWriteTimeout())
	defer waitCancel()
	if err := h.writeMu.lockContext(waitCtx, streamCtx); err != nil {
		return err
	}
	if err := streamCtx.Err(); err != nil {
		h.writeMu.unlock()
		return err
	}
	// Stage 2: write the complete frame under the stream lifetime + connection write timeout.
	// The writer retains h.writeMu until protocol.WriteFrame completes (preserving frame
	// integrity and serializing later writers), while local caller cancellation returns
	// promptly without resetting the shared capabilities stream.
	done := make(chan error, 1)
	go func() {
		defer h.writeMu.unlock()
		writeCtx, cancel := context.WithTimeout(streamCtx, h.streamWriteTimeout())
		defer cancel()
		stop := cancelStreamOnContext(writeCtx, stream)
		defer stop()
		err := protocol.WriteFrame(stream, body)
		if writeCtx.Err() != nil {
			err = writeCtx.Err()
		}
		done <- err
	}()
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		return ctx.Err()
	}
}

func writeHandshake(stream *mux.Stream, handshake *protocol.CapabilityHandshake) error {
	body, err := proto.Marshal(handshake)
	if err != nil {
		return err
	}
	return protocol.WriteFrame(stream, body)
}
