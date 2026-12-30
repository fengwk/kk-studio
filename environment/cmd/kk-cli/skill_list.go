package main

import (
	"context"
	"encoding/json"
	"errors"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/skillset"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
)

// withSkillList keeps host paths local and checks the current grant on every call.
func withSkillList(next, authorize executionipc.Handler, store *skillstore.Store) executionipc.Handler {
	return func(ctx context.Context, identity executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if req.Operation != executionipc.SkillList {
			return next(ctx, identity, req)
		}
		if len(req.Files) != 0 || len(req.Args) > 1 || len(req.Args) == 1 && !skillset.ValidName(req.Args[0]) {
			return nil, executionipc.ErrInvalidArguments
		}
		if store == nil {
			return nil, executionipc.ErrUnavailable
		}
		if err := authorizeLocalOperation(ctx, authorize, identity, req.Operation); err != nil {
			return nil, err
		}
		name := ""
		if len(req.Args) == 1 {
			name = req.Args[0]
		}
		items, err := store.List(name)
		if errors.Is(err, skillstore.ErrUnknownPackage) {
			return nil, executionipc.Diagnostic(err.Error())
		}
		if err != nil {
			return nil, executionipc.ErrUnavailable
		}
		return json.Marshal(items)
	}
}
