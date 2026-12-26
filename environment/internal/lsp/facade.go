package lsp

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

type generation struct {
	mu        sync.Mutex
	service   *Service
	active    int
	retired   bool
	closeOnce sync.Once
	done      chan struct{}
	closeErr  error
}

func newGeneration(service *Service) *generation {
	return &generation{service: service, done: make(chan struct{})}
}
func (g *generation) acquire() (*Service, func()) {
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

// Facade keeps queries and file support stable while configurations hot-swap generations.
type Facade struct {
	mu        sync.RWMutex
	current   *generation
	processes native.Supervisor
	options   PoolOptions
}

func NewFacade(processes native.Supervisor, options PoolOptions) *Facade {
	return &Facade{current: newGeneration(nil), processes: processes, options: options}
}

func (f *Facade) currentService() (*Service, func()) {
	f.mu.RLock()
	service, release := f.current.acquire()
	f.mu.RUnlock()
	return service, release
}
func (f *Facade) Support(path string) Support {
	service, release := f.currentService()
	defer release()
	if service == nil {
		return Support{}
	}
	return service.Support(path)
}
func (f *Facade) FileChanged(path string) {
	service, release := f.currentService()
	defer release()
	if service != nil {
		service.FileChanged(path)
	}
}

// PreparedGeneration separates candidate construction from the atomic publish step.
type PreparedGeneration struct {
	facade     *Facade
	generation *generation
	once       sync.Once
}

func (f *Facade) Prepare(servers []config.LSPServerConfig, environment []string) (*PreparedGeneration, error) {
	d, err := NewDiscovery(servers, ResolverOptionsForEnvironment(environment))
	if err != nil {
		return nil, err
	}
	d.environment = append([]string{}, environment...)
	var service *Service
	if len(servers) > 0 {
		service = NewService(d, f.processes, f.options)
	}
	return &PreparedGeneration{facade: f, generation: newGeneration(service)}, nil
}
func (p *PreparedGeneration) Publish() error {
	if p == nil || p.facade == nil {
		return errors.New("invalid LSP generation")
	}
	var err error
	p.once.Do(func() {
		f := p.facade
		f.mu.Lock()
		old := f.current
		f.current = p.generation
		f.mu.Unlock()
		old.retire()
	})
	return err
}
func (p *PreparedGeneration) Retire() error {
	if p == nil || p.generation == nil {
		return nil
	}
	p.generation.retire()
	<-p.generation.done
	return p.generation.closeErr
}
func (f *Facade) Close() error {
	f.mu.Lock()
	old := f.current
	f.current = newGeneration(nil)
	f.mu.Unlock()
	old.retire()
	<-old.done
	return old.closeErr
}

const queryTimeout = 180 * time.Second

// Query runs one language-server query. Its errors are written for the user of the command
// and never carry raw server output.
func (f *Facade) Query(ctx context.Context, op executionipc.Operation, args []string) (string, error) {
	query, err := parseQuery(op, args)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(ctx, queryTimeout)
	defer cancel()
	service, release := f.currentService()
	defer release()
	if service == nil {
		return "", errors.New("LSP is not configured for this environment")
	}
	output, err := query(ctx, service)
	if err != nil {
		return "", queryError(err)
	}
	return output, nil
}

// parseQuery validates the positional arguments and returns the query they describe.
func parseQuery(op executionipc.Operation, args []string) (func(context.Context, *Service) (string, error), error) {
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
		return func(ctx context.Context, s *Service) (string, error) {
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
		return func(ctx context.Context, s *Service) (string, error) {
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
		return func(ctx context.Context, s *Service) (string, error) {
			return s.JavaDecompile(ctx, path, target)
		}, nil
	default:
		return nil, errors.New("Unknown LSP operation")
	}
}

func queryError(err error) error {
	var timeout *LspTimeoutError
	var lspErr *LspError
	var bootstrap *LspBootstrapError
	switch {
	case errors.As(err, &timeout), errors.Is(err, context.DeadlineExceeded):
		return errors.New("Operation timed out")
	case errors.Is(err, context.Canceled):
		return errors.New("Operation cancelled")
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
