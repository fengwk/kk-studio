package transport

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"slices"
	"strings"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	p "github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

// ErrCapabilityUnavailable distinguishes business admission failures from control failure.
var ErrCapabilityUnavailable = errors.New("capability is not available on this connection")

type capabilitySession struct {
	stream  *mux.Stream
	enabled map[string]bool
	tools   bool
}

func newCapabilityCatalog(entries []*p.CapabilityDescriptor) (*p.CapabilityCatalog, error) {
	catalog := &p.CapabilityCatalog{}
	names := make(map[string]bool, len(entries))
	for _, entry := range entries {
		name := entry.GetName()
		if name == "" || strings.TrimSpace(name) != name || names[name] || entry.GetVersion() != 1 ||
			(name == "ide" && strings.TrimSpace(entry.GetRuntimeBuild()) == "") {
			return nil, errors.New("invalid daemon capability declaration")
		}
		names[name] = true
		catalog.Entries = append(catalog.Entries, proto.CloneOf(entry))
	}
	slices.SortFunc(catalog.Entries, func(a, b *p.CapabilityDescriptor) int { return strings.Compare(a.Name, b.Name) })
	return catalog, nil
}

func isControlMessage(kind p.MessageType) bool {
	switch kind {
	case p.MessageType_SETTINGS, p.MessageType_READY, p.MessageType_HEARTBEAT,
		p.MessageType_RUNTIME_STATUS, p.MessageType_ENVIRONMENT_CONFIG, p.MessageType_UPDATE,
		p.MessageType_UPDATE_RESULT, p.MessageType_ERROR, p.MessageType_RELAY_RTC_SIGNAL, p.MessageType_IDE_LEASE,
		p.MessageType_P2P_SIGNAL, p.MessageType_GRANT_UPDATE, p.MessageType_GRANT_ACK:
		return true
	default:
		return false
	}
}

func (c *ControlConnection) activeCapabilities() *capabilitySession {
	c.selectionMu.RLock()
	defer c.selectionMu.RUnlock()
	if c.selected != nil && c.selected.stream.Context().Err() == nil {
		return c.selected
	}
	return nil
}

// CapabilityEnabled reports whether this generation acknowledged the named capability.
func (c *ControlConnection) CapabilityEnabled(name string) bool {
	select {
	case <-c.negotiated:
		return c.peerCapabilityEnabled(name)
	default:
		return false
	}
}

// A stream OPEN may arrive as soon as the peer reads Applied, while the writer is still returning.
func (c *ControlConnection) peerCapabilityEnabled(name string) bool {
	session := c.activeCapabilities()
	return session != nil && session.enabled[name]
}

func (c *ControlConnection) routePeerStream(stream *mux.Stream) {
	switch stream.Type() {
	case "capabilities":
		if !c.capAttempted && stream.Priority() == 0 && len(stream.Params()) == 0 {
			c.capAttempted = true
			go c.serveCapabilities(stream)
			return
		}
	case "ide-http":
		if stream.Priority() == 1 && c.peerCapabilityEnabled("ide") {
			go serveIDEMuxStream(c.ctx, stream, c.resolver, c.client)
			return
		}
	case "agent-turn":
		if stream.Priority() == 1 && c.localTurns != nil && c.peerCapabilityEnabled("local-agent") {
			go serveAgentTurn(c.ctx, stream, c.localTurns)
			return
		}
	case "relay":
		// Relay still validates the full independently scoped ticket. Check the owning
		// capability before handing admission to the relay implementation.
		if stream.Priority() == relayPriority {
			var request struct{ Operation string }
			params := stream.Params()
			if len(params) <= 16*1024 && json.Unmarshal(params, &request) == nil &&
				((request.Operation == "FILE" && c.peerCapabilityEnabled("file")) ||
					(request.Operation == "EXEC" && c.peerCapabilityEnabled("exec"))) {
				go serveRelay(c.ctx, stream, c.localKey, c.environmentID, c.instanceID, c.generation, c.serveRelayTempFile, c)
				return
			}
		}
	}
	_ = stream.Reset(mux.RefusedStream)
}

func (c *ControlConnection) serveCapabilities(stream *mux.Stream) {
	selected, err := c.negotiateCapabilities(stream)
	if err != nil {
		_ = stream.Reset(mux.ProtocolError)
		if c.ctx.Err() == nil {
			slog.Warn("daemon capability negotiation failed", "error", err)
		}
		return
	}
	defer stream.Reset(mux.Cancel)
	for {
		body, err := p.ReadFrame(stream)
		if err != nil {
			return
		}
		envelope, err := p.UnmarshalEnvelope(body)
		if err != nil || isControlMessage(envelope.GetMessageType()) || envelope.GetEnvironmentId() != c.environmentID {
			_ = stream.Reset(mux.ProtocolError)
			return
		}
		if !selected.allows(envelope) {
			ctx, cancel := context.WithTimeout(c.ctx, controlStreamTimeout)
			err := c.rejectBusiness(ctx, envelope)
			cancel()
			if err != nil {
				return
			}
			continue
		}
		switch envelope.GetMessageType() {
		case p.MessageType_ENV_OPERATION_RECEIPT_QUERY:
			if err := c.replyEnvOperationReceipts(stream.Context(), envelope); err != nil {
				return
			}
		case p.MessageType_ENV_OPERATION_RECEIPT_RESULT:
			_ = stream.Reset(mux.ProtocolError)
			return
		case p.MessageType_TEMP_PUBLICATION_RESULT:
			result := envelope.GetTempPublicationResult()
			if waiter, ok := c.publications.LoadAndDelete(result.RequestId); ok {
				waiter.(chan string) <- result.GetReceiptId()
			}
		default:
			select {
			case c.business <- envelope:
			case <-stream.Context().Done():
				return
			}
		}
	}
}

func (c *ControlConnection) negotiateCapabilities(stream *mux.Stream) (*capabilitySession, error) {
	ctx, cancel := context.WithTimeout(c.ctx, controlStreamTimeout)
	defer cancel()
	stop := cancelMuxStreamOnContext(ctx, stream)
	defer stop()
	if err := stream.Accept(nil); err != nil {
		return nil, err
	}
	if err := writeHandshake(stream, &p.CapabilityHandshake{Body: &p.CapabilityHandshake_Catalog{Catalog: c.catalog}}); err != nil {
		return nil, err
	}
	body, err := p.ReadFrame(stream)
	if err != nil {
		return nil, err
	}
	selection, err := p.DecodeCapabilitySelection(body)
	if err != nil {
		return nil, err
	}
	selected := &capabilitySession{stream: stream, enabled: make(map[string]bool)}
	for _, name := range selection.GetEnabled() {
		_, advertised := slices.BinarySearchFunc(c.catalog.Entries, name, func(entry *p.CapabilityDescriptor, name string) int {
			return strings.Compare(entry.Name, name)
		})
		if !advertised || selected.enabled[name] {
			return nil, errors.New("selection contains an unknown or duplicate capability")
		}
		selected.enabled[name] = true
		switch name {
		case "file", "exec", "ide", "local-agent", "lsp", "mcp":
		default:
			selected.tools = true
		}
	}
	// A peer may open a feature stream as soon as it reads Applied, before the
	// local writer wakes up. Publish atomically with respect to admission.
	c.selectionMu.Lock()
	defer c.selectionMu.Unlock()
	if err := writeHandshake(stream, &p.CapabilityHandshake{Body: &p.CapabilityHandshake_Applied{Applied: &p.CapabilitySelectionApplied{}}}); err != nil {
		return nil, err
	}
	c.selected = selected
	close(c.negotiated)
	return selected, nil
}

func writeHandshake(stream *mux.Stream, handshake *p.CapabilityHandshake) error {
	body, err := proto.Marshal(handshake)
	if err != nil {
		return err
	}
	return p.WriteFrame(stream, body)
}

func (c *ControlConnection) rejectBusiness(ctx context.Context, envelope *p.Envelope) error {
	return c.SendManagement(ctx, &p.Envelope{MessageType: p.MessageType_ERROR, EnvironmentId: &c.environmentID,
		InvocationId: envelope.InvocationId, Payload: &p.Envelope_Error{Error: &p.Error{Message: proto.String(ErrCapabilityUnavailable.Error())}}})
}

func (s *capabilitySession) allows(envelope *p.Envelope) bool {
	switch envelope.GetMessageType() {
	case p.MessageType_INVOKE:
		return s.enabled[envelope.GetInvoke().GetCapabilityId()]
	case p.MessageType_IDE_COMMAND, p.MessageType_IDE_RESULT:
		return s.enabled["ide"]
	case p.MessageType_LOCAL_TURN_CONTROL, p.MessageType_LOCAL_TURN_RESULT:
		return s.enabled["local-agent"]
	case p.MessageType_TEMP_PUBLICATION, p.MessageType_TEMP_PUBLICATION_RESULT:
		return s.enabled["file"]
	case p.MessageType_ENV_OPERATION_RECEIPT_QUERY:
		for _, operation := range envelope.GetEnvOperationReceiptQuery().GetOperations() {
			if !s.allowsReceipt(operation) {
				return false
			}
		}
		return true
	case p.MessageType_ENV_OPERATION_RECEIPT_RESULT:
		for _, receipt := range envelope.GetEnvOperationReceiptResult().GetReceipts() {
			if !s.allowsReceipt(receipt.GetOperation()) {
				return false
			}
		}
		return true
	case p.MessageType_EXECUTION_CALL:
		switch envelope.GetExecutionCall().GetOperation() {
		case "env.list", "env.exec":
			return s.enabled["exec"]
		case "env.cp":
			return s.enabled["file"]
		case "mcp.list", "mcp.call":
			return s.enabled["mcp"]
		case "plugin.list", "plugin.call", "space.inspect", "session.history", "session.export":
			// These Studio operations are issued by an execution grant from either driver.
			return s.enabled["process.exec"] || s.enabled["local-agent"]
		default:
			return false
		}
	case p.MessageType_EXECUTION_RESULT:
		// The runtime correlates this against a call admitted on this generation.
		return true
	case p.MessageType_CANCEL, p.MessageType_RECOVER, p.MessageType_EXECUTION_EXIT_ACK,
		p.MessageType_STARTED, p.MessageType_PROGRESS, p.MessageType_COMPLETED, p.MessageType_FAILED,
		p.MessageType_CANCELLED, p.MessageType_RECOVER_NOT_FOUND, p.MessageType_EXECUTION_EXITED,
		p.MessageType_RESOURCE_UPLOAD_REQUEST, p.MessageType_RESOURCE_UPLOAD_TICKET, p.MessageType_RESOURCE_UPLOAD_COMMIT:
		// These frames carry invocation_id; runtime resolves the owner from the journal.
		return s.tools
	default:
		return false
	}
}

func (s *capabilitySession) allowsReceipt(operation *p.EnvOperationKey) bool {
	return (operation.GetKind() == p.EnvOperationKey_EXEC && s.enabled["exec"]) ||
		(operation.GetKind() == p.EnvOperationKey_COPY && s.enabled["file"])
}

func (c *ControlConnection) sendBusiness(ctx context.Context, envelope *p.Envelope, body []byte) error {
	session := c.activeCapabilities()
	if session == nil || !session.allows(envelope) {
		return ErrCapabilityUnavailable
	}
	c.capWrite.Lock()
	defer c.capWrite.Unlock()
	ctx, cancel := context.WithTimeout(ctx, controlStreamTimeout)
	defer cancel()
	return writeEnvelopeFrame(ctx, session.stream, body)
}

func writeEnvelopeFrame(ctx context.Context, stream *mux.Stream, body []byte) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	stop := cancelMuxStreamOnContext(ctx, stream)
	defer stop()
	err := p.WriteFrame(stream, body)
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return err
}
