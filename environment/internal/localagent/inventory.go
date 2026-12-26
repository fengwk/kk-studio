package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

const (
	maxInventoryResponseBytes = 2 << 20
	inventoryQueryTimeout     = 12 * time.Second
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

func (h *host) Inventory(ctx context.Context, runtime, cwd, kind string) (*p.LocalInventoryResult, error) {
	if !runtimeName(runtime) || !filepath.IsAbs(cwd) || !p.InventoryKindAllowed(kind) {
		return &p.LocalInventoryResult{Kind: p.LocalInventoryResult_UNSUPPORTED}, nil
	}
	ctx, cancel := context.WithTimeout(ctx, inventoryQueryTimeout)
	defer cancel()
	process, err := h.processes.Start(ctx, h.spec("--inventory", runtime, cwd, kind))
	if err != nil {
		return nil, err
	}
	data, exit, err := runOneShot(ctx, process, maxInventoryResponseBytes, "oversized local inventory response")
	if err != nil {
		return nil, err
	}
	if exit.Status.Code == nil || *exit.Status.Code != 0 {
		return nil, errors.New("local inventory query did not complete successfully")
	}
	var decoded inventoryResponse
	if err := json.Unmarshal(data, &decoded); err != nil {
		return nil, errors.New("invalid local inventory response")
	}
	result := &p.LocalInventoryResult{}
	switch decoded.Status {
	case "ok":
		if decoded.Items == nil || len(decoded.Items) > p.MaxInventoryItems {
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
	if item.Name == "" || strings.TrimSpace(item.Name) != item.Name || utf8.RuneCountInString(item.Name) > p.MaxInventoryNameRunes || inventoryControl(item.Name) {
		return false
	}
	if strings.TrimSpace(item.Description) != item.Description || utf8.RuneCountInString(item.Description) > p.MaxInventoryDescriptionRunes || inventoryControl(item.Description) {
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
