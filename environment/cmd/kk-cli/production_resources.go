package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

type networkRuntimeGeneration struct {
	runtime *transport.NetworkRuntime
	leases  int
	retired bool
	drained chan struct{}
}

func (g *networkRuntimeGeneration) release() {
	g.leases--
	if g.retired && g.leases == 0 {
		close(g.drained)
	}
}

const networkShutdownTimeout = 10 * time.Second

// retire and release both run under the store lock.
func (g *networkRuntimeGeneration) retire() {
	g.retired = true
	if g.leases == 0 {
		close(g.drained)
	}
}

type networkRuntimeStore struct {
	mu       sync.Mutex
	current  *networkRuntimeGeneration
	stopping chan struct{}
	done     chan struct{}
	closeErr error
}

func newNetworkRuntimeStore(initial *transport.NetworkRuntime) *networkRuntimeStore {
	return &networkRuntimeStore{
		current:  &networkRuntimeGeneration{runtime: initial, drained: make(chan struct{})},
		stopping: make(chan struct{}),
		done:     make(chan struct{}),
	}
}

func (s *networkRuntimeStore) acquire() (*transport.NetworkRuntime, func(), error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.current == nil {
		return nil, nil, errors.New("outbound network is closed")
	}
	generation := s.current
	generation.leases++
	var once sync.Once
	return generation.runtime, func() {
		once.Do(func() {
			s.mu.Lock()
			generation.release()
			s.mu.Unlock()
		})
	}, nil
}

// RoundTrip adapts the scoped NetworkRuntime API to the MCP client's streaming HTTP API.
// Each exchange takes the current network lease and holds it until its response body closes.
func (s *networkRuntimeStore) RoundTrip(req *http.Request) (*http.Response, error) {
	network, release, err := s.acquire()
	if err != nil {
		if req.Body != nil {
			err = errors.Join(err, req.Body.Close())
		}
		return nil, err
	}
	ready := make(chan *http.Response)
	finished := make(chan error, 1)
	go func() {
		defer close(ready)
		err := network.WithResponse(req.Context(), req, func(resp *http.Response) error {
			closed := make(chan struct{})
			// Leave the original body on resp for WithResponse to close.
			out := *resp
			out.Body = &leasedResponseBody{
				Reader: resp.Body,
				close: sync.OnceValue(func() error {
					close(closed)
					return <-finished
				}),
			}
			ready <- &out
			select {
			case <-closed:
			case <-s.stopping:
			}
			return nil
		})
		release()
		finished <- err
	}()
	if resp := <-ready; resp != nil {
		return resp, nil
	}
	return nil, <-finished
}

type leasedResponseBody struct {
	io.Reader
	close func() error
}

func (b *leasedResponseBody) Close() error { return b.close() }

func (s *networkRuntimeStore) publish(next *transport.NetworkRuntime) (func() error, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.current == nil {
		return nil, errors.New("outbound network is closed")
	}
	previous := s.current
	s.current = &networkRuntimeGeneration{runtime: next, drained: make(chan struct{})}
	previous.retire()
	return func() error {
		select {
		case <-previous.drained:
			return previous.runtime.RetireWhenIdle(context.Background())
		case <-s.stopping:
			return stopNetworkGeneration(previous)
		}
	}, nil
}

func (s *networkRuntimeStore) retireCandidate(candidate *transport.NetworkRuntime) error {
	if candidate == nil {
		return nil
	}
	return candidate.Close(context.Background())
}

// stop starts shutdown before any consumer waits on the current or a retired runtime.
func (s *networkRuntimeStore) stop() {
	s.mu.Lock()
	defer s.mu.Unlock()
	current := s.current
	if current == nil {
		return
	}
	s.current = nil
	current.retire()
	close(s.stopping)
	go func() {
		s.closeErr = stopNetworkGeneration(current)
		close(s.done)
	}()
}

func stopNetworkGeneration(g *networkRuntimeGeneration) error {
	ctx, cancel := context.WithTimeout(context.Background(), networkShutdownTimeout)
	defer cancel()
	// Cancel transport I/O first: an exchange may need that cancellation to return its lease.
	if err := g.runtime.Close(ctx); err != nil {
		return err
	}
	select {
	case <-g.drained:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *networkRuntimeStore) close() error {
	s.stop()
	<-s.done
	return s.closeErr
}

type loginEnvironmentLoader func(context.Context, string) ([]string, error)

func prepareLoginEnvironment(ctx context.Context, candidate *config.DaemonConfig, load loginEnvironmentLoader) ([]string, error) {
	setting := candidate.BashExecutableSetting
	if setting == nil {
		setting = candidate.BashExecutable
	}
	resolvedBash, err := config.ResolveBash(setting)
	if err != nil {
		return nil, fmt.Errorf("configured Bash executable is unavailable: %w", err)
	}
	environment, err := load(ctx, resolvedBash)
	if err != nil {
		return nil, err
	}
	candidate.BashExecutable = &resolvedBash
	candidate.LoginEnvironmentDigest = sha256.Sum256([]byte(strings.Join(environment, "\x00")))
	return environment, nil
}

func prepareProductionEnvironment(servers *lsp.Service, networks *networkRuntimeStore, load loginEnvironmentLoader, loginPath *localAgentPath, mcpManager *hostmcp.Manager) runtime.ConfigurationPreparer {
	return func(ctx context.Context, candidate config.DaemonConfig, previous *config.DaemonConfig) (runtime.PreparedConfiguration, error) {
		environment, err := prepareLoginEnvironment(ctx, &candidate, load)
		if err != nil {
			return nil, err
		}
		policy, err := proxyPolicy(candidate)
		if err != nil {
			return nil, fmt.Errorf("configured proxy is invalid: %w", err)
		}
		prepared := &preparedEnvironment{config: candidate, networks: networks, publishLoginPath: func() {
			loginPath.publish(lsp.ResolverOptionsForEnvironment(environment).Path)
			if mcpManager != nil {
				mcpManager.SetLoginEnvironment(environment)
			}
		}}
		if previous == nil || !reflect.DeepEqual(previous.BashExecutable, candidate.BashExecutable) || previous.LoginEnvironmentDigest != candidate.LoginEnvironmentDigest {
			prepared.lsp, err = servers.PrepareEnvironment(environment)
			if err != nil {
				return nil, err
			}
		}
		if previous == nil || !sameProxy(previous.ProxyURL, candidate.ProxyURL) {
			prepared.network = transport.NewNetworkRuntime(policy)
		}
		return prepared, nil
	}
}

func sameProxy(left, right *string) bool {
	if left == nil || right == nil {
		return left == nil && right == nil
	}
	return *left == *right
}
