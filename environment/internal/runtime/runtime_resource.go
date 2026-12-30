package runtime

import (
	"container/list"
	"context"
	"errors"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

type resourceExchangeKey struct {
	messageType  protocol.MessageType
	invocationID string
	transferID   string
}

const maxRecentResourceExchanges = 256

// resourceExchanges belongs to one connection generation and is guarded by Runtime.mu.
type resourceExchanges struct {
	pending map[resourceExchangeKey]*pendingResourceExchange
	recent  map[resourceExchangeKey]*list.Element
	order   list.List
}

type pendingResourceExchange struct {
	response  chan *protocol.Envelope
	delivered bool
}

func (s *resourceExchanges) remember(key resourceExchangeKey) {
	if entry := s.recent[key]; entry != nil {
		s.order.MoveToBack(entry)
		return
	}
	if s.recent == nil {
		s.recent = make(map[resourceExchangeKey]*list.Element)
	}
	if len(s.recent) == maxRecentResourceExchanges {
		oldest := s.order.Front()
		delete(s.recent, s.order.Remove(oldest).(resourceExchangeKey))
	}
	s.recent[key] = s.order.PushBack(key)
}

type resourceUploadFailure struct {
	cleanupConfirmed bool
}

func (e *resourceUploadFailure) Error() string { return "resource upload failed" }

// RequestTicket requests one binary upload ticket and waits for its correlated control response.
func (r *Runtime) RequestTicket(ctx context.Context, invocationID string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
	if request == nil {
		return nil, errors.New("resource upload request is required")
	}
	envelope := &protocol.Envelope{MessageType: protocol.MessageType_RESOURCE_UPLOAD_REQUEST, InvocationId: stringPtr(invocationID), Payload: &protocol.Envelope_ResourceUploadRequest{ResourceUploadRequest: request}}
	response, err := r.resourceExchange(ctx, protocol.MessageType_RESOURCE_UPLOAD_TICKET, invocationID, request.GetTransferId(), envelope)
	if err != nil {
		return nil, err
	}
	return response.GetResourceUploadTicket(), nil
}

// Commit requests publication of one uploaded resource and waits for its correlated ticket.
func (r *Runtime) Commit(ctx context.Context, invocationID, transferID string, uploadID int64) (*protocol.ResourceUploadTicket, error) {
	envelope := &protocol.Envelope{MessageType: protocol.MessageType_RESOURCE_UPLOAD_COMMIT, InvocationId: stringPtr(invocationID), Payload: &protocol.Envelope_ResourceUploadCommit{ResourceUploadCommit: &protocol.ResourceUploadCommit{TransferId: stringPtr(transferID), UploadId: int64Ptr(uploadID)}}}
	response, err := r.resourceExchange(ctx, protocol.MessageType_RESOURCE_UPLOAD_TICKET, invocationID, transferID, envelope)
	if err != nil {
		return nil, err
	}
	return response.GetResourceUploadTicket(), nil
}

func (r *Runtime) resourceExchange(ctx context.Context, responseType protocol.MessageType, invocationID, transferID string, request *protocol.Envelope) (*protocol.Envelope, error) {
	key := resourceExchangeKey{messageType: responseType, invocationID: invocationID, transferID: transferID}
	r.mu.RLock()
	active := r.connection
	r.mu.RUnlock()
	pending := &pendingResourceExchange{response: make(chan *protocol.Envelope, 1)}
	sendCtx, err := r.registerResourceRequest(ctx, active, key, pending)
	if err != nil {
		return nil, err
	}
	sent := false
	// Only successful sends can leave history. Replace pending with history atomically so the
	// receiver never sees a gap, even when cancellation and a reply arrive together.
	defer func() {
		r.mu.Lock()
		defer r.mu.Unlock()
		if r.connection == active {
			delete(active.resources.pending, key)
			if sent {
				active.resources.remember(key)
			}
		}
	}()
	// Canceling a ticket waiter must not interrupt a frame write on the business stream.
	if err := r.writeBusiness(sendCtx, active, request); err != nil {
		return nil, err
	}
	sent = true
	select {
	case envelope := <-pending.response:
		return envelope, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-active.done:
		return nil, errControlDisconnected
	}
}

func (r *Runtime) registerResourceRequest(ctx context.Context, active *activeConnection, key resourceExchangeKey, pending *pendingResourceExchange) (context.Context, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if active == nil || r.connection != active {
		return nil, errControlDisconnected
	}
	if !r.bound {
		return nil, errUnbound
	}
	if !r.ready {
		return nil, errNotReady
	}
	owner, exists := r.journal.Get(key.invocationID)
	if !exists || owner.CapabilityID == "" {
		return nil, errors.New("invocation ownership is not recorded")
	}
	if !active.connection.CapabilityEnabled(owner.CapabilityID) {
		return nil, errCapabilityDisabled
	}
	sendCtx := r.sendCtx
	if sendCtx == nil {
		sendCtx = context.Background()
	}
	if err := sendCtx.Err(); err != nil {
		return nil, err
	}
	if active.resources.pending[key] != nil {
		return nil, errors.New("duplicate resource transfer request")
	}
	if active.resources.pending == nil {
		active.resources.pending = make(map[resourceExchangeKey]*pendingResourceExchange)
	}
	active.resources.pending[key] = pending
	return sendCtx, nil
}

func (r *Runtime) routeResourceTicket(active *activeConnection, envelope *protocol.Envelope) error {
	if envelope.MessageType != protocol.MessageType_RESOURCE_UPLOAD_TICKET {
		return errors.New("resource ticket payload is invalid")
	}
	payload, ok := envelope.Payload.(*protocol.Envelope_ResourceUploadTicket)
	if !ok || payload.ResourceUploadTicket == nil {
		return errors.New("resource ticket payload is invalid")
	}
	transferID := payload.ResourceUploadTicket.GetTransferId()
	if transferID == "" || envelope.GetInvocationId() == "" {
		return errors.New("resource ticket payload is invalid")
	}
	key := resourceExchangeKey{messageType: envelope.MessageType, invocationID: envelope.GetInvocationId(), transferID: transferID}
	r.mu.Lock()
	defer r.mu.Unlock()
	if active == nil || r.connection != active {
		return errControlDisconnected
	}
	// Once a same-key retry starts writing, the wire format cannot distinguish its response
	// from an earlier attempt's. Give the current waiter the first matching reply only.
	if pending := active.resources.pending[key]; pending != nil {
		if !pending.delivered {
			pending.delivered = true
			pending.response <- envelope
		}
		return nil
	}
	if active.resources.recent[key] != nil {
		return nil
	}
	return errors.New("unsolicited resource ticket")
}
