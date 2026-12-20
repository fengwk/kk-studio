package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"path/filepath"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

const (
	maxInventoryItems            = 256
	maxInventoryNameRunes        = 256
	maxInventoryDescriptionRunes = 512
	maxInventoryResponseBytes    = 2 << 20
	inventoryQueryTimeout        = 12 * time.Second
)

type inventoryResponse struct {
	Status  string          `json:"status"`
	Partial bool            `json:"partial"`
	Items   []inventoryItem `json:"items"`
}

type inventoryItem struct {
	Name        string `json:"name"`
	Description string `json:"description"`
}

func inventoryKindAllowed(kind string) bool {
	switch kind {
	case "skills", "commands", "tools", "mcpServers", "models":
		return true
	}
	return false
}

func (h *host) Inventory(ctx context.Context, runtime, cwd, kind string) (*p.LocalInventoryResult, error) {
	if !runtimeName(runtime) || !filepath.IsAbs(cwd) || !inventoryKindAllowed(kind) {
		return &p.LocalInventoryResult{Kind: p.LocalInventoryResult_UNSUPPORTED}, nil
	}
	ctx, cancel := context.WithTimeout(ctx, inventoryQueryTimeout)
	defer cancel()
	process, err := h.processes.Start(ctx, h.spec("--inventory", runtime, cwd, kind))
	if err != nil {
		return nil, err
	}
	defer process.Stdout().Close()
	defer process.Stderr().Close()
	_ = process.Stdin().Close()
	go io.Copy(io.Discard, process.Stderr())
	type readResult struct {
		data []byte
		err  error
	}
	read := make(chan readResult, 1)
	go func() {
		data, err := io.ReadAll(io.LimitReader(process.Stdout(), maxInventoryResponseBytes+1))
		read <- readResult{data: data, err: err}
	}()
	var response readResult
	select {
	case response = <-read:
		if len(response.data) > maxInventoryResponseBytes {
			response.err = errors.New("oversized local inventory response")
		}
	case <-ctx.Done():
		response.err = ctx.Err()
	}
	exit := settle(process, ctx, response.err != nil)
	if err := errors.Join(response.err, exit.Err); err != nil {
		return nil, err
	}
	if exit.Status.Code == nil || *exit.Status.Code != 0 {
		return nil, errors.New("local inventory query did not complete successfully")
	}
	var decoded inventoryResponse
	if err := json.Unmarshal(response.data, &decoded); err != nil {
		return nil, errors.New("invalid local inventory response")
	}
	result := &p.LocalInventoryResult{}
	switch decoded.Status {
	case "ok":
		if decoded.Items == nil || len(decoded.Items) > maxInventoryItems {
			return nil, errors.New("invalid local inventory response")
		}
		result.Kind = p.LocalInventoryResult_OK
		result.Partial = decoded.Partial
		for _, item := range decoded.Items {
			if !validInventoryItem(item) {
				return nil, errors.New("invalid local inventory response")
			}
			result.Items = append(result.Items, &p.LocalInventoryItem{Name: item.Name, Description: item.Description})
		}
	case "unsupported":
		if len(decoded.Items) != 0 {
			return nil, errors.New("invalid local inventory response")
		}
		result.Kind = p.LocalInventoryResult_UNSUPPORTED
	case "unavailable":
		if len(decoded.Items) != 0 {
			return nil, errors.New("invalid local inventory response")
		}
		result.Kind = p.LocalInventoryResult_UNAVAILABLE
	default:
		return nil, errors.New("invalid local inventory status")
	}
	return result, nil
}

func validInventoryItem(item inventoryItem) bool {
	if item.Name == "" || strings.TrimSpace(item.Name) != item.Name || utf8.RuneCountInString(item.Name) > maxInventoryNameRunes || inventoryControl(item.Name) {
		return false
	}
	if strings.TrimSpace(item.Description) != item.Description || utf8.RuneCountInString(item.Description) > maxInventoryDescriptionRunes || inventoryControl(item.Description) {
		return false
	}
	return true
}

func inventoryControl(value string) bool {
	for _, character := range value {
		if unicode.IsControl(character) {
			return true
		}
	}
	return false
}

func (s *Service) inventory(ctx context.Context, query *p.LocalInventoryQuery, out *p.LocalTurnResult) *p.LocalTurnResult {
	if s.host == nil {
		out.Inventory = &p.LocalInventoryResult{Kind: p.LocalInventoryResult_UNAVAILABLE}
		return out
	}
	result, err := s.host.Inventory(ctx, query.GetRuntime(), query.GetCwd(), query.GetKind())
	if err != nil || result == nil {
		out.Inventory = &p.LocalInventoryResult{Kind: p.LocalInventoryResult_UNAVAILABLE}
		return out
	}
	out.Inventory = result
	return out
}
