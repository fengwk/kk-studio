package lsp

import (
	"context"
	"errors"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// session groups discovery and the reusable process pool for one configuration generation.
type session struct {
	disabled  bool
	Discovery *Discovery
	Pool      *Pool
}

func newSession(discovery *Discovery, processes native.Supervisor, options PoolOptions) *session {
	return &session{Discovery: discovery, Pool: NewPool(discovery, processes, options)}
}

// Support reports whether the path matches a configured server and whether it is installed.
func (s *session) Support(path string) Support { return s.Discovery.Support(path) }
func (s *session) Close() error                { return s.Pool.Close() }

func (s *session) GotoDefinition(ctx context.Context, path string, line, character int) (string, error) {
	lease, err := s.Pool.Lease(ctx, path)
	if err != nil {
		return "", err
	}
	defer lease.Release()
	items, err := lease.Client.Definition(ctx, path, line, character)
	return strings.Join(items, "\n"), err
}

func (s *session) WorkspaceSymbols(ctx context.Context, path, query string, limit int) (string, error) {
	if strings.TrimSpace(query) == "" || limit < 0 || limit > 500 {
		return "", errors.New("workspace symbols require a non-blank query and a limit between 0 and 500")
	}
	lease, err := s.Pool.Lease(ctx, path)
	if err != nil {
		return "", err
	}
	defer lease.Release()
	items, err := lease.Client.WorkspaceSymbols(ctx, query, limit)
	return strings.Join(items, "\n"), err
}

func (s *session) JavaDecompile(ctx context.Context, path string, target classTarget) (string, error) {
	server, ok := s.Discovery.Server(path)
	if !ok || server.ID != "jdtls" {
		return "", &LspError{Message: "decompile requires a Java source path"}
	}
	lease, err := s.Pool.Lease(ctx, path)
	if err != nil {
		return "", err
	}
	defer lease.Release()
	return lease.Client.JavaDecompile(ctx, target)
}
