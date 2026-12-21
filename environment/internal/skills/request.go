// Package skills implements the Environment card's managed skill installation,
// discovery, verification, update and removal operations.
package skills

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/skillset"
)

// Request is the single JSON object accepted by Execute.
type Request struct {
	Action     string            `json:"action"`
	Repository string            `json:"repository,omitempty"`
	Ref        string            `json:"ref,omitempty"`
	Commit     string            `json:"commit,omitempty"`
	Names      []string          `json:"names,omitempty"`
	Patterns   []string          `json:"patterns,omitempty"`
	Expected   map[string]string `json:"expected,omitempty"`
}

// Item is one skill in a management result. Path is always a repository-relative
// path, never a host absolute path.
type Item struct {
	Name         string `json:"name"`
	Description  string `json:"description,omitempty"`
	Repository   string `json:"repository,omitempty"`
	Ref          string `json:"ref,omitempty"`
	Path         string `json:"path,omitempty"`
	Commit       string `json:"commit,omitempty"`
	ContentHash  string `json:"contentHash,omitempty"`
	TargetCommit string `json:"targetCommit,omitempty"`
	Status       string `json:"status"`
}

// Result is the single JSON object returned by Execute.
type Result struct {
	Items []Item `json:"items"`
}

// Execute runs one management action against the environment card at cardRoot.
func Execute(ctx context.Context, cardRoot string, request []byte) ([]byte, error) {
	if len(request) > maxRequestBytes {
		return nil, fail("LIMIT_EXCEEDED", 413, "request exceeds %d bytes", maxRequestBytes)
	}
	if !utf8.Valid(request) {
		return nil, fail("INVALID_REQUEST", 400, "request must be valid UTF-8")
	}
	req, err := decodeRequest(request)
	if err != nil {
		return nil, err
	}
	result, err := req.run(ctx, cardRoot)
	if err != nil {
		return nil, err
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, internalError("could not encode result", err)
	}
	return data, nil
}

// Run applies the wire size limit to requests constructed by the CLI.
func (req Request) Run(ctx context.Context, cardRoot string) (Result, error) {
	data, err := json.Marshal(req)
	if err != nil {
		return Result{}, internalError("could not encode skills request", err)
	}
	if len(data) > maxRequestBytes {
		return Result{}, fail("LIMIT_EXCEEDED", 413, "request exceeds %d bytes", maxRequestBytes)
	}
	return req.run(ctx, cardRoot)
}

func (req Request) run(ctx context.Context, cardRoot string) (Result, error) {
	if err := validateRequest(req); err != nil {
		return Result{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, req.timeout())
	defer cancel()
	root, err := openCard(cardRoot)
	if err != nil {
		return Result{}, err
	}
	defer root.close()

	var result Result
	switch req.Action {
	case "list":
		result, err = executeList(ctx, root)
	case "discover":
		result, err = executeDiscover(ctx, root, req)
	case "add":
		result, err = executeAdd(ctx, root, req)
	case "check":
		result, err = executeCheck(ctx, root, req)
	case "update":
		result, err = executeUpdate(ctx, root, req)
	case "remove":
		result, err = executeRemove(ctx, root, req)
	default:
		err = fail("INVALID_REQUEST", 400, "unknown action")
	}
	if err != nil {
		return Result{}, err
	}
	if result.Items == nil {
		result.Items = []Item{}
	}
	return result, nil
}

func (req Request) timeout() time.Duration {
	switch req.Action {
	case "add", "update", "remove":
		return writeTimeout
	}
	return previewTimeout
}

func decodeRequest(data []byte) (Request, error) {
	if len(bytes.TrimSpace(data)) == 0 {
		return Request{}, fail("INVALID_REQUEST", 400, "request body is required")
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	var req Request
	if err := decoder.Decode(&req); err != nil {
		return Request{}, fail("INVALID_REQUEST", 400, "invalid request JSON")
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return Request{}, fail("INVALID_REQUEST", 400, "request must contain one JSON object")
	}
	if req.Action == "" {
		return Request{}, fail("INVALID_REQUEST", 400, "action is required")
	}
	return req, nil
}

func validateRequest(req Request) error {
	if req.Expected != nil {
		if len(req.Expected) > maxSkills {
			return fail("INVALID_REQUEST", 400, "expected contains too many entries")
		}
		for name, hash := range req.Expected {
			if !skillset.ValidName(name) {
				return fail("INVALID_REQUEST", 400, "expected contains an invalid skill name")
			}
			if !validContentHash(hash) {
				return fail("INVALID_REQUEST", 400, "expected contains an invalid content hash")
			}
		}
	}
	if len(req.Names)+len(req.Patterns) > maxSkills {
		return fail("INVALID_REQUEST", 400, "request selects too many names or patterns")
	}
	if err := validateNames(req.Names); err != nil {
		return err
	}
	for _, pattern := range req.Patterns {
		if err := validatePattern(pattern); err != nil {
			return err
		}
	}
	switch req.Action {
	case "list":
		if req.Repository != "" || req.Ref != "" || req.Commit != "" || len(req.Names) != 0 ||
			len(req.Patterns) != 0 || len(req.Expected) != 0 {
			return fail("INVALID_REQUEST", 400, "list accepts no arguments")
		}
	case "discover":
		if req.Repository == "" || req.Commit != "" || len(req.Expected) != 0 {
			return fail("INVALID_REQUEST", 400, "discover requires repository and no commit or expected")
		}
		if req.Ref != "" {
			if err := validateRefInput(req.Ref); err != nil {
				return err
			}
		}
	case "add":
		if req.Repository == "" || req.Commit == "" || len(req.Expected) != 0 {
			return fail("INVALID_REQUEST", 400, "add requires repository and commit without expected")
		}
		if len(req.Names) == 0 && len(req.Patterns) == 0 {
			return fail("INVALID_REQUEST", 400, "add requires names or patterns")
		}
		if !validCommit(req.Commit) {
			return fail("INVALID_REQUEST", 400, "commit must be a full 40-character hexadecimal commit")
		}
		if req.Ref != "" {
			if err := validateRefInput(req.Ref); err != nil {
				return err
			}
		}
	case "check":
		if req.Repository != "" || req.Ref != "" || req.Commit != "" || len(req.Patterns) != 0 || len(req.Expected) != 0 {
			return fail("INVALID_REQUEST", 400, "check accepts only optional names")
		}
	case "update":
		if len(req.Names) != 1 || len(req.Expected) != 1 || len(req.Patterns) != 0 {
			return fail("INVALID_REQUEST", 400, "update requires exactly one name and one expected content hash")
		}
		if req.Expected[req.Names[0]] == "" {
			return fail("INVALID_REQUEST", 400, "update expected must map the updated name to its current content hash")
		}
		if req.Commit == "" || !validCommit(req.Commit) {
			return fail("INVALID_REQUEST", 400, "update requires a full 40-character target commit")
		}
		if req.Ref != "" {
			if err := validateRefInput(req.Ref); err != nil {
				return err
			}
		}
	case "remove":
		if len(req.Names) == 0 || req.Repository != "" || req.Ref != "" || req.Commit != "" || len(req.Patterns) != 0 {
			return fail("INVALID_REQUEST", 400, "remove requires names and expected without repository, ref, commit or patterns")
		}
		if len(req.Expected) != len(req.Names) {
			return fail("INVALID_REQUEST", 400, "remove expected must contain exactly the removed names")
		}
		for _, name := range req.Names {
			if req.Expected[name] == "" {
				return fail("INVALID_REQUEST", 400, "remove expected must contain every removed name")
			}
		}
	}
	return nil
}

func validateNames(names []string) error {
	seen := make(map[string]struct{}, len(names))
	for _, name := range names {
		if !skillset.ValidName(name) {
			return fail("INVALID_REQUEST", 400, "invalid skill name")
		}
		if _, duplicate := seen[name]; duplicate {
			return fail("INVALID_REQUEST", 400, "duplicate skill name in request")
		}
		seen[name] = struct{}{}
	}
	return nil
}

// openCard verifies the bound card root before any lock or write.
type cardRoot struct {
	path string
	root *os.Root
}

func openCard(cardRootPath string) (*cardRoot, error) {
	if cardRootPath == "" || strings.ContainsRune(cardRootPath, 0) || !filepath.IsAbs(cardRootPath) {
		return nil, fail("CARD_INVALID", 400, "an absolute card root is required")
	}
	cleaned := filepath.Clean(cardRootPath)
	info, err := os.Lstat(cleaned)
	if errors.Is(err, os.ErrNotExist) {
		return nil, fail("CARD_NOT_FOUND", 404, "environment card directory does not exist")
	}
	if err != nil {
		return nil, internalError("could not inspect environment card", err)
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return nil, fail("CARD_INVALID", 409, "environment card root must be a real directory")
	}
	root, err := os.OpenRoot(cleaned)
	if err != nil {
		return nil, internalError("could not open environment card", err)
	}
	return &cardRoot{path: cleaned, root: root}, nil
}

func (c *cardRoot) close() {
	_ = c.root.Close()
}
