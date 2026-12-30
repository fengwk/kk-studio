package main

import (
	"errors"
	"path/filepath"
	"slices"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// Shell-relative paths must be resolved at the caller, not in the daemon process.
func resolveLSPPaths(op executionipc.Operation, a *operands) error {
	path, err := filepath.Abs(a.subject)
	if err != nil {
		return errors.New("could not resolve the LSP path")
	}
	a.subject = path
	if op == executionipc.LSPJavaDecompile && !strings.Contains(a.options["target"], "jdt://") {
		path, err = filepath.Abs(a.options["target"])
		if err != nil {
			return errors.New("could not resolve the class path")
		}
		a.options["target"] = path
	}
	return nil
}

// The native query facade still accepts positional operands. Keep its conversion on
// the daemon side so IPC has only the canonical subject and named values.
func nativeLSPQueryOperands(op executionipc.Operation, args []string) ([]string, bool) {
	a, ok := parseOperands(localSyntax[string(op)], args)
	if !ok || !slices.Equal(args, a.canonical()) || !validLocalOperands(op, a) {
		return nil, false
	}
	switch op {
	case executionipc.LSPGotoDefinition:
		native := []string{a.subject, a.options["line"]}
		if character := a.options["character"]; character != "" {
			native = append(native, character)
		}
		return native, true
	case executionipc.LSPWorkspaceSymbols:
		return []string{a.subject, a.options["query"], a.options["limit"]}, true
	default:
		return []string{a.subject, a.options["target"]}, true
	}
}
