// Package documents serves one environment's shared drafts to authorized IDE
// management connections. Bind and revoke the connection at the transport.
package documents

import (
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/ide/documentstore"
	"golang.org/x/time/rate"
)

const (
	maxClients       = 64
	maxDocuments     = 64
	maxClientDocs    = 32
	maxRequestIDs    = 16384
	maxInFlight      = 8
	requestsPerSec   = 40
	requestBurst     = 80
	diskPollInterval = time.Second
)

// Hub serializes store calls and event publication. The store is exclusively
// owned by this Hub; the transport owns connection authorization and epochs.
type Hub struct {
	mu       sync.Mutex
	store    *documentstore.Store
	clients  map[string]*Client
	docs     map[string]*subscription
	inFlight chan struct{}
	watch    chan struct{}
}

type subscription struct {
	revision uint64
	clients  map[*Client]struct{}
}

type Client struct {
	hub    *Hub
	ctx    context.Context
	id     string
	closed atomic.Bool
	busy   atomic.Bool
	rate   *rate.Limiter

	// Protected by hub.mu.
	emit func([]byte) bool
	stop func() bool
	docs map[string]struct{}
	ids  map[string]struct{}
}

func New(store *documentstore.Store) *Hub {
	return &Hub{
		store: store, clients: make(map[string]*Client), docs: make(map[string]*subscription),
		inFlight: make(chan struct{}, maxInFlight),
	}
}

// Connect uses the trusted, unique transport connection ID and lifetime.
// Cancel that lifetime on loss of authorization or rebinding. emit must only
// attempt a nonblocking queue write of the read-only frame, never call back
// into the Hub, and may run during a request. A false result retires the Client
// and drops subscriptions.
func (h *Hub) Connect(ctx context.Context, clientID string, emit func([]byte) bool) *Client {
	c := &Client{hub: h, ctx: ctx, id: clientID}
	h.mu.Lock()
	defer h.mu.Unlock()
	if ctx.Err() != nil || emit == nil || clientID == "" || h.clients[clientID] != nil || len(h.clients) >= maxClients {
		c.closed.Store(true)
		return c
	}
	c.emit = emit
	c.rate = rate.NewLimiter(requestsPerSec, requestBurst)
	c.docs, c.ids = make(map[string]struct{}), make(map[string]struct{})
	h.clients[clientID] = c
	c.stop = context.AfterFunc(ctx, c.Close)
	return c
}

func (c *Client) available(ctx context.Context) bool {
	return !c.closed.Load() && c.ctx.Err() == nil && ctx.Err() == nil
}

func (c *Client) Request(ctx context.Context, raw []byte) []byte {
	if len(raw) > maxFrame {
		return encode(reply{Code: "LIMIT"})
	}
	if !c.available(ctx) {
		return encode(reply{ID: rejectedID(raw), Code: "UNAVAILABLE"})
	}
	if !c.busy.CompareAndSwap(false, true) {
		return encode(reply{ID: rejectedID(raw), Code: "LIMIT"})
	}
	defer c.busy.Store(false)
	if !c.rate.Allow() {
		return encode(reply{ID: rejectedID(raw), Code: "LIMIT"})
	}
	h := c.hub
	select {
	case h.inFlight <- struct{}{}:
		defer func() { <-h.inFlight }()
	default:
		return encode(reply{ID: rejectedID(raw), Code: "LIMIT"})
	}
	q, code := decode(raw)
	r := c.handle(ctx, q, code)
	r.ID, r.OK = q.id, r.Code == ""
	if data := encode(r); len(data) <= maxFrame {
		return data
	}
	return encode(reply{ID: q.id, Code: "LIMIT"})
}

func (c *Client) handle(ctx context.Context, q request, code string) reply {
	h := c.hub
	h.mu.Lock()
	defer h.mu.Unlock()
	if !c.available(ctx) {
		return reply{Code: "UNAVAILABLE"}
	}
	if q.id != "" {
		if _, used := c.ids[q.id]; used {
			return reply{Code: "INVALID"}
		}
		if len(c.ids) >= maxRequestIDs {
			return reply{Code: "LIMIT"}
		}
		c.ids[q.id] = struct{}{}
	}
	if code != "" {
		return reply{Code: code}
	}
	switch q.op {
	case "list":
		paths, err := h.store.ListDirty()
		if err != nil {
			return reply{Code: codeFor(err)}
		}
		if paths == nil {
			paths = []string{}
		}
		return reply{Paths: &paths}
	case "open":
		return c.open(ctx, q.path)
	}
	if _, ok := c.docs[q.path]; !ok {
		return reply{Code: "UNAVAILABLE"}
	}
	if q.op == "close" {
		h.unsubscribe(c, q.path)
		return reply{}
	}

	o, err := h.refresh(q.path, nil)
	if err != nil {
		return reply{Code: codeFor(err)}
	}
	if !c.available(ctx) {
		return reply{Code: "UNAVAILABLE"}
	}
	current := snapshot(o.Document, o.Conflict)
	if q.op == "disk" {
		if o.DiskError != nil {
			code := codeFor(o.DiskError)
			if code == "UNAVAILABLE" || code == "INVALID" {
				code = "DISK_CHANGED"
			}
			return reply{Code: code, Document: &current}
		}
		return reply{Disk: &diskSnapshot{body(o.Disk), hex.EncodeToString(o.Digest[:])}}
	}
	if q.revision != o.Revision {
		return reply{Code: "STALE", Document: &current}
	}
	// Lifetime cancellation must reach the final Store publication check, not
	// just the checks around dispatch. The request can also cancel on its own.
	mutation, cancel := context.WithCancel(c.ctx)
	defer cancel()
	stop := context.AfterFunc(ctx, cancel)
	defer stop()
	var d documentstore.Document
	conflict := false
	switch q.op {
	case "edit":
		if !matches(current.Text, q.text, q.edits) {
			return reply{Code: "INVALID"}
		}
		text := q.text
		if bytes.HasPrefix(o.Base, []byte(bom)) {
			text = bom + text
		} else if strings.HasPrefix(text, bom) {
			// Adding an encoding marker via body text would change its meaning
			// on reopen. Only a marker originally on disk is carried forward.
			return reply{Code: "INVALID"}
		}
		if text == string(o.Draft) {
			return reply{Document: &current}
		}
		if !c.available(ctx) {
			return reply{Code: "UNAVAILABLE"}
		}
		d, err = h.store.Update(mutation, q.path, q.revision, []byte(text), nil)
		conflict = o.Conflict
	case "save":
		if o.Conflict {
			return reply{Code: "DISK_CHANGED", Document: &current}
		}
		if !c.available(ctx) {
			return reply{Code: "UNAVAILABLE"}
		}
		d, err = h.store.Save(mutation, q.path, q.revision)
	case "revert":
		if !c.available(ctx) {
			return reply{Code: "UNAVAILABLE"}
		}
		d, err = h.store.Revert(mutation, q.path, q.revision, q.digest)
	}
	if err != nil {
		if errors.Is(err, documentstore.ErrDiskChanged) || errors.Is(err, documentstore.ErrRevision) {
			if latest, refreshErr := h.refresh(q.path, nil); refreshErr == nil {
				current = snapshot(latest.Document, latest.Conflict)
			}
			return reply{Code: codeFor(err), Document: &current}
		}
		return reply{Code: codeFor(err)}
	}
	result := snapshot(d, conflict)
	h.publish(d, result, q.edits, c)
	return reply{Document: &result}
}

func (c *Client) open(ctx context.Context, path string) reply {
	h := c.hub
	d, err := h.store.Open(path)
	if err != nil {
		return reply{Code: codeFor(err)}
	}
	_, subscribed := c.docs[d.Path]
	s := h.docs[d.Path]
	if !c.available(ctx) || (!subscribed && (len(c.docs) >= maxClientDocs || s == nil && len(h.docs) >= maxDocuments)) {
		if s == nil {
			_ = h.store.Forget(d.Path, d.Revision)
		}
		if !c.available(ctx) {
			return reply{Code: "UNAVAILABLE"}
		}
		return reply{Code: "LIMIT"}
	}
	if s == nil {
		s = &subscription{revision: d.Revision, clients: make(map[*Client]struct{})}
		h.docs[d.Path] = s
	}
	c.docs[d.Path], s.clients[c] = struct{}{}, struct{}{}
	o, err := h.refresh(d.Path, c)
	if err != nil || !c.available(ctx) {
		if !subscribed {
			h.unsubscribe(c, d.Path)
		}
		if err != nil {
			return reply{Code: codeFor(err)}
		}
		return reply{Code: "UNAVAILABLE"}
	}
	if h.watch == nil {
		h.watch = make(chan struct{})
		go h.poll(h.watch)
	}
	current := snapshot(o.Document, o.Conflict)
	return reply{Document: &current}
}

func (h *Hub) refresh(path string, skip *Client) (documentstore.Observation, error) {
	o, err := h.store.Refresh(path)
	if s := h.docs[path]; err == nil && s != nil && s.revision != o.Revision {
		h.publish(o.Document, snapshot(o.Document, o.Conflict), nil, skip)
	}
	return o, err
}

func (h *Hub) publish(d documentstore.Document, wire document, edits []edit, skip *Client) {
	s := h.docs[d.Path]
	if s == nil || s.revision == d.Revision {
		return
	}
	base := s.revision
	s.revision = d.Revision
	var data []byte
	for peer := range s.clients {
		if peer == skip {
			continue
		}
		if !peer.available(peer.ctx) {
			h.closeLocked(peer)
			continue
		}
		if data == nil {
			message := change{"change", wire, strconv.FormatUint(base, 10), edits}
			data = encode(message)
			if len(data) > maxFrame {
				message.Edits = nil
				data = encode(message)
			}
		}
		if !peer.emit(data) {
			h.closeLocked(peer)
		}
	}
}

func (h *Hub) poll(stop chan struct{}) {
	ticker := time.NewTicker(diskPollInterval)
	defer ticker.Stop()
	for {
		select {
		case <-stop:
			return
		case <-ticker.C:
			h.mu.Lock()
			paths := make([]string, 0, len(h.docs))
			for path := range h.docs {
				paths = append(paths, path)
			}
			h.mu.Unlock()
			for _, path := range paths {
				h.mu.Lock()
				if h.watch != stop {
					h.mu.Unlock()
					return
				}
				if h.docs[path] != nil {
					_, _ = h.refresh(path, nil)
				}
				h.mu.Unlock()
			}
		}
	}
}

func (c *Client) Close() {
	c.closed.Store(true)
	h := c.hub
	h.mu.Lock()
	defer h.mu.Unlock()
	h.closeLocked(c)
}

func (h *Hub) closeLocked(c *Client) {
	c.closed.Store(true)
	if h.clients[c.id] != c {
		return
	}
	delete(h.clients, c.id)
	c.stop()
	for path := range c.docs {
		h.unsubscribe(c, path)
	}
	c.docs, c.ids, c.emit, c.stop = nil, nil, nil, nil
}

func (h *Hub) unsubscribe(c *Client, path string) {
	delete(c.docs, path)
	s := h.docs[path]
	delete(s.clients, c)
	if len(s.clients) == 0 {
		_ = h.store.Forget(path, s.revision)
		delete(h.docs, path)
	}
	if len(h.docs) == 0 && h.watch != nil {
		close(h.watch)
		h.watch = nil
	}
}
