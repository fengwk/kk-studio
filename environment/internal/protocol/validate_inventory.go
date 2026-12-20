package protocol

import (
	"strings"
	"unicode/utf8"
)

const (
	maxInventoryItems            = 256
	maxInventoryNameRunes        = 256
	maxInventoryDescriptionRunes = 512
	maxInventoryCwdChars         = 2048
)

func inventoryKindAllowed(kind string) bool {
	switch kind {
	case "skills", "commands", "tools", "mcpServers", "models":
		return true
	}
	return false
}

func validateLocalInventoryQuery(q *LocalInventoryQuery) error {
	if q == nil {
		return invalid("local inventory query is required")
	}
	runtime := q.GetRuntime()
	if strings.TrimSpace(runtime) != runtime || runtime == "" || utf16Length(runtime) > 128 || hasControl(runtime) {
		return invalid("local inventory query requires a bounded runtime")
	}
	cwd := q.GetCwd()
	if !absolutePath(cwd) || strings.IndexByte(cwd, 0) >= 0 || strings.TrimSpace(cwd) != cwd || utf16Length(cwd) > maxInventoryCwdChars || hasControl(cwd) {
		return invalid("local inventory query cwd must be an absolute path without NUL or control characters")
	}
	if !inventoryKindAllowed(q.GetKind()) {
		return invalid("local inventory query kind is invalid")
	}
	return nil
}

func validateLocalInventoryResult(v *LocalTurnResult) error {
	if v == nil || v.GetInventory() == nil {
		return nil
	}
	if v.GetTurnId() != "" {
		return invalid("local inventory result must not declare a turn ID")
	}
	result := v.GetInventory()
	switch result.GetKind() {
	case LocalInventoryResult_OK, LocalInventoryResult_UNSUPPORTED, LocalInventoryResult_UNAVAILABLE:
	default:
		return invalid("local inventory result kind is invalid")
	}
	if len(result.GetItems()) > maxInventoryItems {
		return invalid("local inventory result has too many items")
	}
	if result.GetKind() != LocalInventoryResult_OK && len(result.GetItems()) != 0 {
		return invalid("local inventory result must not carry items unless ok")
	}
	for _, item := range result.GetItems() {
		if item == nil {
			return invalid("local inventory result item is invalid")
		}
		name := item.GetName()
		if name == "" || strings.TrimSpace(name) != name || utf8.RuneCountInString(name) > maxInventoryNameRunes || hasControl(name) {
			return invalid("local inventory result item name is invalid")
		}
		description := item.GetDescription()
		if strings.TrimSpace(description) != description || utf8.RuneCountInString(description) > maxInventoryDescriptionRunes || hasControl(description) {
			return invalid("local inventory result item description is invalid")
		}
	}
	return nil
}
