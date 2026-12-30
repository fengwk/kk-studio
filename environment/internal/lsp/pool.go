package lsp

import (
	"context"
	"encoding/json"
	"errors"
	"reflect"
	"sort"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// PoolOptions controls process reuse and graceful shutdown.
type PoolOptions struct{ IdleTimeout, ShutdownGrace, InitializeTimeout time.Duration }
type poolEntry struct {
	key            string
	client         *Client
	inFlight       int
	timer          *time.Timer
	idleGeneration uint64
}
type boot struct {
	serverID  string
	done      chan struct{}
	cancel    context.CancelFunc
	client    *Client
	err       error
	waiters   int
	retryable bool
}
type retirement struct {
	serverID string
	done     chan struct{}
	err      error
}

// Pool reuses one LSP client per structured workspace/server configuration key.
type Pool struct {
	mu        sync.Mutex
	discovery *Discovery
	processes native.Supervisor
	options   PoolOptions
	entries   map[string]*poolEntry
	boots     map[string]*boot
	retiring  map[string]*retirement
	closing   bool
	closeDone chan struct{}
	closeErr  error
}
type Lease struct {
	Client      *Client
	pool        *Pool
	entry       *poolEntry
	once        sync.Once
	unlockQuery func()
}

func NewPool(discovery *Discovery, processes native.Supervisor, options PoolOptions) *Pool {
	if options.IdleTimeout == 0 {
		options.IdleTimeout = 5 * time.Minute
	}
	if options.ShutdownGrace == 0 {
		options.ShutdownGrace = time.Second
	}
	if options.InitializeTimeout == 0 {
		options.InitializeTimeout = 180 * time.Second
	}
	return &Pool{discovery: discovery, processes: processes, options: options, entries: map[string]*poolEntry{}, boots: map[string]*boot{}, retiring: map[string]*retirement{}, closeDone: make(chan struct{})}
}
func poolKey(root string, server ServerConfig) string {
	b, _ := json.Marshal([]any{root, server.ID, server.Command, server.Extensions, server.RootMarkers, server.FirstMatchMarkers, server.Env})
	return string(b)
}

func (p *Pool) resolveServer(ctx context.Context, server ServerConfig) (ServerConfig, string, error) {
	if c := p.discovery.local; c != nil {
		info, resolved := c.resolve(ctx, c.entries[server.ID])
		if ctx.Err() != nil {
			return server, "", contextFailure(ctx)
		}
		switch info.Status {
		case available:
			return resolved, resolved.Command[0], nil
		case notInstalled:
			return server, "", &LspError{Message: "LSP server '" + server.ID + "' is not installed. Run kk-cli lsp install " + server.ID}
		default:
			return server, "", &LspError{Message: "LSP server '" + server.ID + "' is unavailable: " + info.Reason}
		}
	}
	executable, err := p.discovery.RequireExecutable(server)
	return server, executable, err
}

func (p *Pool) Lease(ctx context.Context, path string) (*Lease, error) {
	if ctx.Err() != nil {
		return nil, contextFailure(ctx)
	}
	server, err := p.discovery.RequireServer(path)
	if err != nil {
		return nil, err
	}
	var unlockQuery func()
	if c := p.discovery.local; c != nil {
		e := c.entries[server.ID]
		if !e.query.TryRLock() {
			return nil, ErrInUse
		}
		unlockQuery = e.query.RUnlock
		defer func() {
			if unlockQuery != nil {
				unlockQuery()
			}
		}()
	}
	server, executable, err := p.resolveServer(ctx, server)
	if err != nil {
		return nil, err
	}
	root, err := p.discovery.WorkspaceRoot(server, path)
	if err != nil {
		return nil, err
	}
	key := poolKey(root, server)
	for {
		if ctx.Err() != nil {
			return nil, contextFailure(ctx)
		}
		lease, retry, err := p.awaitLease(ctx, key, server, root, executable)
		if retry {
			continue
		}
		if lease != nil {
			lease.unlockQuery, unlockQuery = unlockQuery, nil
		}
		return lease, err
	}
}

// awaitLease runs one lease attempt; retry asks the caller to re-enter the loop.
func (p *Pool) awaitLease(ctx context.Context, key string, server ServerConfig, root, executable string) (*Lease, bool, error) {
	p.mu.Lock()
	if p.closing {
		done := p.closeDone
		p.mu.Unlock()
		select {
		case <-ctx.Done():
			return nil, false, contextFailure(ctx)
		case <-done:
			return nil, false, &LspError{Message: "LSP service is closed"}
		}
	}
	if old, ok := p.retiring[key]; ok {
		p.mu.Unlock()
		return p.awaitRetirement(ctx, old)
	}
	if entry := p.entries[key]; entry != nil {
		if entry.client.IsAlive() {
			if entry.timer != nil {
				entry.timer.Stop()
				entry.timer = nil
			}
			entry.idleGeneration++
			entry.inFlight++
			p.mu.Unlock()
			return &Lease{Client: entry.client, pool: p, entry: entry}, false, nil
		}
		// Do not replace an exited server until its managed scope is cleaned up.
		r := p.beginRetirement(entry)
		p.mu.Unlock()
		go p.finishRetirement(entry, r)
		return p.awaitRetirement(ctx, r)
	}
	b := p.boots[key]
	if b == nil {
		bootCtx, cancel := context.WithCancel(context.Background())
		b = &boot{serverID: server.ID, done: make(chan struct{}), cancel: cancel}
		p.boots[key] = b
		go p.start(bootCtx, key, server, root, executable, b)
	}
	b.waiters++
	p.mu.Unlock()
	return p.awaitBoot(ctx, key, b)
}

func (p *Pool) awaitRetirement(ctx context.Context, r *retirement) (*Lease, bool, error) {
	select {
	case <-ctx.Done():
		return nil, false, contextFailure(ctx)
	case <-r.done:
		if r.err != nil {
			return nil, false, r.err
		}
		return nil, true, nil
	}
}

// awaitBoot waits for the shared launch; retry asks the caller to re-enter the lease loop.
func (p *Pool) awaitBoot(ctx context.Context, key string, b *boot) (*Lease, bool, error) {
	select {
	case <-ctx.Done():
		p.mu.Lock()
		b.waiters--
		if b.waiters == 0 && p.boots[key] == b {
			b.cancel()
		}
		p.mu.Unlock()
		return nil, false, contextFailure(ctx)
	case <-b.done:
		p.mu.Lock()
		b.waiters--
		if b.err != nil {
			p.mu.Unlock()
			return nil, false, b.err
		}
		if p.closing {
			done := p.closeDone
			p.mu.Unlock()
			select {
			case <-ctx.Done():
				return nil, false, contextFailure(ctx)
			case <-done:
				return nil, false, &LspError{Message: "LSP service is closed"}
			}
		}
		entry := p.entries[key]
		if entry == nil || !entry.client.IsAlive() {
			p.mu.Unlock()
			return nil, true, nil
		}
		entry.idleGeneration++
		entry.inFlight++
		if entry.timer != nil {
			entry.timer.Stop()
			entry.timer = nil
		}
		p.mu.Unlock()
		return &Lease{Client: entry.client, pool: p, entry: entry}, false, nil
	}
}

func (p *Pool) start(ctx context.Context, key string, server ServerConfig, root, executable string, b *boot) {
	environment := append([]string(nil), p.discovery.environment...)
	environmentKeys := make([]string, 0, len(server.Env))
	for key := range server.Env {
		environmentKeys = append(environmentKeys, key)
	}
	sort.Strings(environmentKeys)
	for _, key := range environmentKeys {
		environment = append(environment, key+"="+server.Env[key])
	}
	client, err := Launch(ctx, server, root, executable, p.processes, environment)
	if err == nil {
		b.client = client
		err = client.Initialize(ctx, p.options.InitializeTimeout)
	}
	if err != nil && client != nil {
		if stopErr := client.Stop(p.options.ShutdownGrace); stopErr != nil {
			const message = "LSP client startup failed and cleanup failed"
			err = &LspBootstrapError{
				Message:   message,
				Converged: false,
				Cause:     &LspAggregateError{Message: message, Errors: []error{err, stopErr}},
			}
		} else {
			b.retryable = true
			var bootstrap *LspBootstrapError
			if errors.As(err, &bootstrap) {
				bootstrap.Converged = true
			} else {
				err = &LspBootstrapError{Message: err.Error(), Converged: true, Cause: err}
			}
		}
	}
	p.mu.Lock()
	b.err = err
	if err == nil && !p.closing {
		entry := &poolEntry{key: key, client: client}
		p.entries[key] = entry
		go p.retireOnExit(entry)
		b.client = client
		if p.boots[key] == b {
			delete(p.boots, key)
		}
	} else if err != nil {
		var be *LspBootstrapError
		if b.retryable || (errors.As(err, &be) && be.Converged) {
			delete(p.boots, key)
		}
	}
	close(b.done)
	p.mu.Unlock()
}
func (l *Lease) Release() {
	l.once.Do(func() {
		p := l.pool
		p.mu.Lock()
		e := l.entry
		if e.inFlight > 0 {
			e.inFlight--
		}
		if e.inFlight == 0 && !p.closing && p.entries[e.key] == e {
			if e.timer != nil {
				e.timer.Stop()
			}
			e.idleGeneration++
			generation := e.idleGeneration
			e.timer = time.AfterFunc(p.options.IdleTimeout, func() { p.retire(e, generation) })
		}
		p.mu.Unlock()
		if l.unlockQuery != nil {
			l.unlockQuery()
		}
	})
}
func (p *Pool) retire(e *poolEntry, generation uint64) {
	p.mu.Lock()
	if p.entries[e.key] != e || e.inFlight != 0 || p.closing || e.idleGeneration != generation {
		p.mu.Unlock()
		return
	}
	r := p.beginRetirement(e)
	p.mu.Unlock()
	p.finishRetirement(e, r)
}

func (p *Pool) retireOnExit(e *poolEntry) {
	<-e.client.exitSignal
	p.mu.Lock()
	if p.closing || p.entries[e.key] != e {
		p.mu.Unlock()
		return
	}
	r := p.beginRetirement(e)
	p.mu.Unlock()
	p.finishRetirement(e, r)
}

// beginRetirement records cleanup under the pool lock so Close and Lease share its result.
func (p *Pool) beginRetirement(e *poolEntry) *retirement {
	if e.timer != nil {
		e.timer.Stop()
	}
	delete(p.entries, e.key)
	r := &retirement{serverID: e.client.server.ID, done: make(chan struct{})}
	p.retiring[e.key] = r
	return r
}

func (p *Pool) finishRetirement(e *poolEntry, r *retirement) {
	r.err = e.client.Stop(p.options.ShutdownGrace)
	p.mu.Lock()
	if r.err == nil {
		delete(p.retiring, e.key)
	}
	close(r.done)
	p.mu.Unlock()
}
func (p *Pool) Client(path string) *Client {
	server, ok := p.discovery.Server(path)
	if !ok {
		return nil
	}
	if c := p.discovery.local; c != nil {
		e := c.entries[server.ID]
		if !e.query.TryRLock() {
			return nil
		}
		defer e.query.RUnlock()
		var err error
		server, _, err = p.resolveServer(context.Background(), server)
		if err != nil {
			return nil
		}
	}
	root, err := p.discovery.WorkspaceRoot(server, path)
	if err != nil {
		return nil
	}
	key := poolKey(root, server)
	p.mu.Lock()
	defer p.mu.Unlock()
	e := p.entries[key]
	if e == nil || !e.client.IsAlive() {
		return nil
	}
	return e.client
}

// stopServer is called with the server's exclusive query lock held.
func (p *Pool) stopServer(ctx context.Context, id string) error {
	p.mu.Lock()
	if p.closing {
		p.mu.Unlock()
		return errors.New("LSP service is closing")
	}
	for _, b := range p.boots {
		if b.serverID == id {
			select {
			case <-b.done:
				p.mu.Unlock()
				return b.err // a failed boot with unconfirmed cleanup remains registered
			default:
				p.mu.Unlock()
				return ErrInUse
			}
		}
	}
	for _, e := range p.entries {
		if e.client.server.ID == id && e.inFlight != 0 {
			p.mu.Unlock()
			return ErrInUse
		}
	}
	var pending []*retirement
	for _, r := range p.retiring {
		if r.serverID == id {
			pending = append(pending, r)
		}
	}
	for _, e := range p.entries {
		if e.client.server.ID == id {
			r := p.beginRetirement(e)
			pending = append(pending, r)
			go p.finishRetirement(e, r)
		}
	}
	p.mu.Unlock()
	var failures []error
	for _, r := range pending {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-r.done:
			if r.err != nil {
				failures = append(failures, r.err)
			}
		}
	}
	if len(failures) != 0 {
		return &LspCleanupError{Failures: failures}
	}
	return nil
}

// drainSnapshot captures the pool state that Close finishes outside the lock.
type drainSnapshot struct {
	boots       []*boot
	entries     []*poolEntry
	retirements []*retirement
}

// beginClose marks the pool closed and captures what must be drained; closed reports a repeat call.
func (p *Pool) beginClose() (drainSnapshot, bool, error) {
	p.mu.Lock()
	if p.closing {
		done := p.closeDone
		p.mu.Unlock()
		<-done
		return drainSnapshot{}, true, p.closeErr
	}
	p.closing = true
	snapshot := drainSnapshot{
		boots:       make([]*boot, 0, len(p.boots)),
		entries:     make([]*poolEntry, 0, len(p.entries)),
		retirements: make([]*retirement, 0, len(p.retiring)),
	}
	for _, b := range p.boots {
		b.cancel()
		snapshot.boots = append(snapshot.boots, b)
	}
	for _, e := range p.entries {
		if e.timer != nil {
			e.timer.Stop()
		}
		snapshot.entries = append(snapshot.entries, e)
	}
	for _, r := range p.retiring {
		snapshot.retirements = append(snapshot.retirements, r)
	}
	p.entries = map[string]*poolEntry{}
	p.mu.Unlock()
	return snapshot, false, nil
}

// drain stops every boot, entry and retirement once and reports distinct failures.
func (p *Pool) drain(snapshot drainSnapshot) []error {
	var failures []error
	seenFailures := map[error]struct{}{}
	addFailure := func(err error) {
		typeOf := reflect.TypeOf(err)
		if typeOf != nil && typeOf.Comparable() {
			if _, exists := seenFailures[err]; exists {
				return
			}
			seenFailures[err] = struct{}{}
		}
		failures = append(failures, err)
	}
	stopped := map[*Client]bool{}
	stopOnce := func(client *Client) {
		if client == nil || stopped[client] {
			return
		}
		stopped[client] = true
		if err := client.Stop(p.options.ShutdownGrace); err != nil {
			addFailure(err)
		}
	}
	for _, b := range snapshot.boots {
		<-b.done
		if b.err != nil {
			var be *LspBootstrapError
			if errors.As(b.err, &be) && !be.Converged {
				addFailure(b.err)
			}
			continue
		}
		stopOnce(b.client)
	}
	for _, e := range snapshot.entries {
		stopOnce(e.client)
	}
	for _, r := range snapshot.retirements {
		<-r.done
		if r.err != nil {
			addFailure(r.err)
		}
	}
	return failures
}

func (p *Pool) Close() error {
	snapshot, closed, err := p.beginClose()
	if closed {
		return err
	}
	if failures := p.drain(snapshot); len(failures) > 0 {
		p.closeErr = &LspCleanupError{Failures: failures}
	}
	p.mu.Lock()
	close(p.closeDone)
	p.mu.Unlock()
	return p.closeErr
}
