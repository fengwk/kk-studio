package lsp

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

type generation struct {
	mu        sync.Mutex
	service   *session
	active    int
	retired   bool
	closeOnce sync.Once
	done      chan struct{}
	closeErr  error
}

func newGeneration(service *session) *generation {
	return &generation{service: service, done: make(chan struct{})}
}
func (g *generation) acquire() (*session, func()) {
	g.mu.Lock()
	g.active++
	s := g.service
	g.mu.Unlock()
	return s, func() {
		g.mu.Lock()
		g.active--
		closeNow := g.retired && g.active == 0
		g.mu.Unlock()
		if closeNow {
			// Retiring a generation must not extend the last query's deadline.
			go g.close()
		}
	}
}
func (g *generation) retire() {
	g.mu.Lock()
	g.retired = true
	closeNow := g.active == 0
	g.mu.Unlock()
	if closeNow {
		g.close()
	}
}
func (g *generation) close() {
	g.closeOnce.Do(func() {
		defer close(g.done)
		if g.service != nil {
			g.closeErr = g.service.Close()
		}
	})
	<-g.done
}

// Service keeps queries and file support stable while configurations hot-swap generations.
type Service struct {
	mu        sync.RWMutex
	current   *generation
	processes native.Supervisor
	options   PoolOptions
	local     LocalOptions
	manifest  []catalogEntry
	retired   []*generation
	lifetime  context.Context
	stop      context.CancelFunc
}

func (f *Service) currentService() (*session, func()) {
	f.mu.RLock()
	service, release := f.current.acquire()
	f.mu.RUnlock()
	return service, release
}
func (f *Service) Support(path string) Support {
	service, release := f.currentService()
	defer release()
	if service == nil || service.disabled {
		return Support{}
	}
	return service.Support(path)
}
func (f *Service) operationContext(ctx context.Context) (context.Context, func()) {
	ctx, cancel := context.WithCancel(ctx)
	unregister := context.AfterFunc(f.lifetime, cancel)
	if f.lifetime.Err() != nil {
		cancel()
	}
	return ctx, func() {
		unregister()
		cancel()
	}
}

// PreparedGeneration separates candidate construction from the atomic publish step.
type PreparedGeneration struct {
	owner      *Service
	generation *generation
}

func (f *Service) PrepareEnvironment(environment []string) (*PreparedGeneration, error) {
	options := f.local
	options.Environment = environment
	session, err := newLocalSession(options, f.processes, f.options, f.manifest)
	if err != nil {
		return nil, err
	}
	return &PreparedGeneration{owner: f, generation: newGeneration(session)}, nil
}

// Publish serves new queries from this generation and retires the previous one.
func (p *PreparedGeneration) Publish() {
	p.owner.mu.Lock()
	old := p.owner.current
	p.owner.current = p.generation
	p.owner.retired = append(p.owner.retired, old)
	p.owner.pruneRetired()
	p.owner.mu.Unlock()
	old.retire()
}

// Retire closes a generation that was not published.
func (p *PreparedGeneration) Retire() error {
	p.generation.retire()
	<-p.generation.done
	return p.generation.closeErr
}

// An uninstall must not remove files still used by a previous login generation.
func (f *Service) pruneRetired() {
	f.retired = slices.DeleteFunc(f.retired, generationClosed)
}
func generationClosed(g *generation) bool {
	select {
	case <-g.done:
		return g.closeErr == nil
	default:
		return false
	}
}
func (f *Service) Close() error {
	// Operations may hold a generation lease or the configuration read lock.
	f.stop()
	f.mu.Lock()
	old := f.current
	f.current = newGeneration(nil)
	retired := f.retired
	f.retired = nil
	f.mu.Unlock()
	old.retire()
	<-old.done
	err := old.closeErr
	for _, g := range retired {
		<-g.done
		err = errors.Join(err, g.closeErr)
	}
	return err
}

const queryTimeout = 180 * time.Second

// Query runs one language-server query. Its errors are written for the user of the command
// and never carry raw server output.
func (f *Service) Query(ctx context.Context, op executionipc.Operation, args []string) (string, error) {
	query, err := parseQuery(op, args)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(ctx, queryTimeout)
	defer cancel()
	ctx, finish := f.operationContext(ctx)
	defer finish()
	service, release := f.currentService()
	defer release()
	if service == nil || service.disabled {
		return "", errors.New("LSP is not configured for this environment")
	}
	output, err := query(ctx, service)
	if err != nil {
		return "", queryError(err)
	}
	return output, nil
}

// parseQuery validates the positional arguments and returns the query they describe.
func parseQuery(op executionipc.Operation, args []string) (func(context.Context, *session) (string, error), error) {
	switch op {
	case executionipc.LSPGotoDefinition:
		path, err := queryPath(args, 3, "<path> <line> [<character>]")
		if err != nil {
			return nil, err
		}
		line, err := strconv.Atoi(args[1])
		if err != nil || line < 1 {
			return nil, errors.New("line must be a positive integer")
		}
		character := 1
		if len(args) == 3 {
			character, err = strconv.Atoi(args[2])
			if err != nil || character < 1 {
				return nil, errors.New("character must be a positive integer")
			}
		}
		return func(ctx context.Context, s *session) (string, error) {
			return s.GotoDefinition(ctx, path, line, character)
		}, nil
	case executionipc.LSPWorkspaceSymbols:
		path, err := queryPath(args, 3, "<path> <query> [<limit>]")
		if err != nil {
			return nil, err
		}
		query, limit := args[1], 50
		if strings.TrimSpace(query) == "" {
			return nil, errors.New("query must not be blank")
		}
		if len(args) == 3 {
			limit, err = strconv.Atoi(args[2])
			if err != nil || limit < 0 || limit > 500 {
				return nil, errors.New("limit must be an integer between 0 and 500")
			}
		}
		return func(ctx context.Context, s *session) (string, error) {
			return s.WorkspaceSymbols(ctx, path, query, limit)
		}, nil
	case executionipc.LSPJavaDecompile:
		path, err := queryPath(args, 2, "<path> <target>")
		if err != nil {
			return nil, err
		}
		target, err := parseClassTarget(args[1])
		if err != nil {
			return nil, err
		}
		return func(ctx context.Context, s *session) (string, error) {
			return s.JavaDecompile(ctx, path, target)
		}, nil
	default:
		return nil, &LspError{Message: "Unknown LSP operation"}
	}
}

func queryError(err error) error {
	var timeout *LspTimeoutError
	var lspErr *LspError
	var bootstrap *LspBootstrapError
	switch {
	case errors.As(err, &timeout), errors.Is(err, context.DeadlineExceeded):
		return &LspError{Message: "Operation timed out"}
	case errors.Is(err, context.Canceled):
		return &LspError{Message: "Operation cancelled"}
	case errors.As(err, &lspErr):
		return errors.New(lspErr.Error())
	case errors.As(err, &bootstrap):
		return errors.New(bootstrap.Error())
	default:
		return errors.New("LSP query failed")
	}
}

// queryPath checks the argument count and resolves the source file every query starts with.
func queryPath(args []string, most int, usage string) (string, error) {
	if len(args) < 2 || len(args) > most {
		return "", errors.New("Expected " + usage)
	}
	path := args[0]
	if !filepath.IsAbs(path) {
		return "", errors.New("path must be an absolute path")
	}
	real, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", errors.New("path does not exist or is not accessible")
	}
	info, err := os.Stat(real)
	if err != nil {
		return "", errors.New("path does not exist or is not accessible")
	}
	if !info.Mode().IsRegular() {
		return "", errors.New("path must be a regular file")
	}
	return real, nil
}
