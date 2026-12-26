package lsp

import (
	"context"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// Service groups discovery and the reusable process pool for one configuration generation.
type Service struct {
	Discovery *Discovery
	Pool      *Pool
}

func NewService(discovery *Discovery, processes native.Supervisor, options PoolOptions) *Service {
	return &Service{Discovery: discovery, Pool: NewPool(discovery, processes, options)}
}

// Support reports whether the path matches a configured server and whether it is installed.
func (s *Service) Support(path string) Support { return s.Discovery.Support(path) }
func (s *Service) FileChanged(path string) {
	if client := s.Pool.Client(path); client != nil {
		client.Refresh(path)
	}
}
func (s *Service) Close() error { return s.Pool.Close() }

func (s *Service) GotoDefinition(ctx context.Context, path string, line, character int) (string, error) {
	lease, err := s.Pool.Lease(ctx, path)
	if err != nil {
		return "", err
	}
	defer lease.Release()
	items, err := lease.Client.Definition(ctx, path, line, character)
	return strings.Join(items, "\n"), err
}

func (s *Service) WorkspaceSymbols(ctx context.Context, path, query string, limit int) (string, error) {
	lease, err := s.Pool.Lease(ctx, path)
	if err != nil {
		return "", err
	}
	defer lease.Release()
	items, err := lease.Client.WorkspaceSymbols(ctx, query, limit)
	return strings.Join(items, "\n"), err
}

func (s *Service) JavaDecompile(ctx context.Context, path string, target classTarget) (string, error) {
	lease, err := s.Pool.Lease(ctx, path)
	if err != nil {
		return "", err
	}
	defer lease.Release()
	return lease.Client.JavaDecompile(ctx, target)
}
