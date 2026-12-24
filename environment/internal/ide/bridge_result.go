package ide

import (
	"encoding/json"
	"errors"
	"math"
	"path/filepath"
	"strconv"
	"unicode/utf16"
	"unicode/utf8"
)

func bridgeResultFromJSON(raw map[string]json.RawMessage) (BridgeResult, error) {
	result := BridgeResult{OK: rawBool(raw, "ok"), Code: rawString(raw, "code"), Message: rawString(raw, "message")}
	if result.Directory = rawString(raw, "directory"); result.Directory != "" && !utf8.ValidString(result.Directory) {
		return BridgeResult{}, errors.New("invalid result")
	}
	result.Complete, _ = rawBoolPointer(raw, "complete")
	result.Omitted, _ = rawIntegerPointer(raw, "omitted")
	if omitted, present := raw["omitted"]; present && string(omitted) != "null" && result.Omitted == nil {
		return BridgeResult{}, errors.New("invalid snapshot omission count")
	}
	if documents, ok := raw["documents"]; ok {
		var input []json.RawMessage
		if err := json.Unmarshal(documents, &input); err != nil || input == nil || len(input) > bridgeMaxSnapshotDocuments {
			return BridgeResult{}, errors.New("invalid snapshot documents")
		}
		result.Documents = make([]BridgeDocument, 0, len(input))
		var total int64
		for _, encoded := range input {
			var fields map[string]json.RawMessage
			if err := json.Unmarshal(encoded, &fields); err != nil || fields == nil {
				return BridgeResult{}, errors.New("invalid snapshot document")
			}
			var path, text string
			pathRaw, hasPath := fields["path"]
			textRaw, hasText := fields["text"]
			if !hasPath || !hasText || string(pathRaw) == "null" || string(textRaw) == "null" || json.Unmarshal(pathRaw, &path) != nil || json.Unmarshal(textRaw, &text) != nil {
				return BridgeResult{}, errors.New("invalid snapshot document")
			}
			if path == "" || !filepath.IsAbs(path) || len(utf16.Encode([]rune(path))) > bridgeMaxSnapshotPathChars || hasControl(path) {
				return BridgeResult{}, errors.New("invalid snapshot path")
			}
			total += int64(len(text))
			if total > bridgeMaxBodyBytes {
				return BridgeResult{}, errors.New("snapshot exceeds bridge limit")
			}
			result.Documents = append(result.Documents, BridgeDocument{Path: path, Text: text})
		}
	}
	return result, nil
}

func rawString(raw map[string]json.RawMessage, key string) string {
	var value string
	_ = json.Unmarshal(raw[key], &value)
	return value
}
func rawBool(raw map[string]json.RawMessage, key string) bool {
	var value bool
	_ = json.Unmarshal(raw[key], &value)
	return value
}
func rawBoolPointer(raw map[string]json.RawMessage, key string) (*bool, bool) {
	encoded, ok := raw[key]
	if !ok || string(encoded) == "null" {
		return nil, false
	}
	var value bool
	if json.Unmarshal(encoded, &value) != nil {
		return nil, false
	}
	return &value, true
}
func rawIntegerPointer(raw map[string]json.RawMessage, key string) (*int64, bool) {
	encoded, ok := raw[key]
	if !ok || string(encoded) == "null" {
		return nil, false
	}
	value, err := strconv.ParseFloat(string(encoded), 64)
	if err != nil || math.IsNaN(value) || math.IsInf(value, 0) || math.Trunc(value) != value || value < 0 || value > 1<<53-1 {
		return nil, false
	}
	integer := int64(value)
	return &integer, true
}
