package executionipc

import (
	"context"
	"errors"
	"sync"
)

// IssueForCall binds a grant to the parent context. The caller revokes it at execution completion.
func IssueForCall(ctx context.Context, registry *Registry, identity Identity) (string, func(), error) {
	if registry == nil {
		return "", nil, errors.New("execution registry is unavailable")
	}
	handle, err := registry.issue(ctx, identity)
	if err != nil {
		return "", nil, err
	}
	var once sync.Once
	revoke := func() { once.Do(func() { registry.Revoke(handle) }) }
	return handle, revoke, nil
}
