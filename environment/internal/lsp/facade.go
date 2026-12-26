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

// Query runs an execution-scoped LSP operation against the current configuration.
func (f *Facade) Query(ctx context.Context, op executionipc.Operation, args []string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, queryTimeout)
	defer cancel()
	if ctx.Err() != nil {
		return "", queryError(contextFailure(ctx))
	}
	path, arguments, err := queryArguments(op, args)
	if err != nil {
		return "", err
	}
	service, release := f.currentService()
	defer release()
	if service == nil {
		return "", errors.New("LSP is not configured for this environment")
	}
	var output string
	switch op {
	case executionipc.LSPGotoDefinition:
		output, err = service.GotoDefinition(ctx, path, arguments.line, arguments.character)
	case executionipc.LSPWorkspaceSymbols:
		output, err = service.WorkspaceSymbols(ctx, path, arguments.query, arguments.limit)
	case executionipc.LSPJavaDecompile:
		output, err = service.JavaDecompile(ctx, path, arguments.target)
	}
	if err != nil {
		return "", queryError(err)
	}
	return output, nil
}

type lspArguments struct {
	query     string
	target    classTarget
	line      int
	character int
	limit     int
}

func queryArguments(op executionipc.Operation, args []string) (string, lspArguments, error) {
	var parsed lspArguments
	var usage string
	maxArgs := 3
	switch op {
	case executionipc.LSPGotoDefinition:
		usage = "<path> <line> [<character>]"
	case executionipc.LSPWorkspaceSymbols:
		usage = "<path> <query> [<limit>]"
	case executionipc.LSPJavaDecompile:
		usage = "<path> <target>"
		maxArgs = 2
	default:
		return "", parsed, errors.New("Unknown LSP operation")
	}
	if len(args) < 2 || len(args) > maxArgs {
		return "", parsed, errors.New("Expected " + usage)
	}
	path, err := queryPath(args[0])
	if err != nil {
		return "", parsed, err
	}
	switch op {
	case executionipc.LSPGotoDefinition:
		parsed.line, err = strconv.Atoi(args[1])
		if err != nil || parsed.line < 1 {
			return "", parsed, errors.New("line must be a positive integer")
		}
		parsed.character = 1
		if len(args) == 3 {
			parsed.character, err = strconv.Atoi(args[2])
			if err != nil || parsed.character < 1 {
				return "", parsed, errors.New("character must be a positive integer")
			}
		}
	case executionipc.LSPWorkspaceSymbols:
		parsed.query = args[1]
		if strings.TrimSpace(parsed.query) == "" {
			return "", parsed, errors.New("query must not be blank")
		}
		parsed.limit = 50
		if len(args) == 3 {
			parsed.limit, err = strconv.Atoi(args[2])
			if err != nil || parsed.limit < 0 || parsed.limit > 500 {
				return "", parsed, errors.New("limit must be an integer between 0 and 500")
			}
		}
	case executionipc.LSPJavaDecompile:
		parsed.target, err = parseClassTarget(args[1])
		if err != nil {
			return "", parsed, err
		}
	}
	return path, parsed, nil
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

func queryPath(path string) (string, error) {
	if strings.TrimSpace(path) == "" {
		return "", errors.New("path is required")
	}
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
