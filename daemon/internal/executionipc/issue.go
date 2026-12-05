package executionipc

import (
	"context"
	"errors"
	"sync"
)

// IssueForCall creates a grant scoped to one process.exec call and revokes it as soon as that
// call returns or its context is canceled. The returned revoke function is safe to defer.
func IssueForCall(ctx context.Context, registry *Registry, identity Identity, operations ...Operation) (string, func(), error) {
	if registry == nil {
		return "", nil, errors.New("execution registry is unavailable")
	}
	handle, err := registry.issue(ctx, identity, operations...)
	if err != nil {
		return "", nil, err
	}
	var once sync.Once
	revoke := func() { once.Do(func() { registry.Revoke(handle) }) }
	return handle, revoke, nil
}
