package ide

import (
	"context"
	"net/http"
	"net/url"
	"unicode/utf8"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const bridgeDocumentMaxFrame = 16 << 20
const bridgeDocumentQueue = 4

func (b *Bridge) handleDocuments(w http.ResponseWriter, r *http.Request) {
	// The Bearer holder here is the trusted Node management peer. Browser origins
	// are not supported, including same-origin requests to this loopback server.
	if len(r.Header.Values("Origin")) != 0 {
		bridgeRespond(w, http.StatusForbidden, "forbidden")
		return
	}
	query, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil || len(query) != 2 {
		bridgeRespond(w, http.StatusBadRequest, "invalid document binding")
		return
	}
	viewID, validView := oneQuery(query, "viewId")
	epochText, validEpoch := oneQuery(query, "bindingEpoch")
	epoch, err := parseBridgeEpoch(epochText)
	if !validView || !uuid.Canonical(viewID) || !validEpoch || err != nil {
		bridgeRespond(w, http.StatusBadRequest, "invalid document binding")
		return
	}
	b.mu.Lock()
	s, closed := b.documentOwner, b.closed
	b.mu.Unlock()
	if closed || s == nil || s.documents == nil {
		bridgeRespond(w, http.StatusServiceUnavailable, "shared documents are unavailable")
		return
	}
	ctx, stream := s.admitDocuments(r.Context(), viewID, epoch)
	if stream == nil {
		bridgeRespond(w, http.StatusGone, "view binding is retired")
		return
	}
	defer s.operations.Done()
	defer s.releaseStream(stream)
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		return
	}
	// Revocation closes the wire even if the Hub is still settling a request.
	stopWire := context.AfterFunc(ctx, func() { _ = conn.CloseNow() })
	defer stopWire()
	defer conn.CloseNow()
	conn.SetReadLimit(bridgeDocumentMaxFrame)
	b.serveDocuments(ctx, s, stream, conn)
}

func (b *Bridge) serveDocuments(ctx context.Context, s *Service, stream *activeIdeStream, conn *websocket.Conn) {
	incoming := make(chan []byte, bridgeDocumentQueue)
	outgoing := make(chan []byte, bridgeDocumentQueue)
	emit := func(frame []byte) bool {
		if ctx.Err() == nil && len(frame) > 0 && len(frame) <= bridgeDocumentMaxFrame {
			select {
			case outgoing <- frame:
				return true
			default:
			}
		}
		stream.cancel()
		return false
	}
	readDone, writeDone := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(readDone)
		defer stream.cancel()
		for {
			messageType, frame, err := conn.Read(ctx)
			if err != nil || messageType != websocket.MessageText || !utf8.Valid(frame) {
				return
			}
			select {
			case incoming <- frame:
			case <-ctx.Done():
				return
			default:
				return
			}
		}
	}()
	go func() {
		defer close(writeDone)
		defer stream.cancel()
		for {
			select {
			case <-ctx.Done():
				return
			case <-b.closeDone:
				return
			case frame := <-outgoing:
				if ctx.Err() != nil {
					return
				}
				frame = s.documents.publicFrame(frame)
				if !s.documentsAuthorized(ctx, stream) {
					return
				}
				if frame == nil {
					continue
				}
				writeCtx, cancel := context.WithTimeout(ctx, bridgeCommandTimeout)
				err := conn.Write(writeCtx, websocket.MessageText, frame)
				cancel()
				if err != nil {
					return
				}
			}
		}
	}()
	defer func() {
		stream.cancel()
		<-readDone
		<-writeDone
	}()
	// The service chooses the opaque Hub subscriber identity. JSON cannot change
	// the managed binding, nor select another Client within the Hub.
	client := s.documents.hub.Connect(ctx, uuid.New(), emit)
	defer client.Close()
	for {
		select {
		case <-ctx.Done():
			return
		case frame := <-incoming:
			if !s.documentsAuthorized(ctx, stream) || !emit(client.Request(ctx, frame)) {
				return
			}
		}
	}
}
