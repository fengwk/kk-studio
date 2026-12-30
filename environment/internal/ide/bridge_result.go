package ide

import (
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"errors"
	"math"
	"path/filepath"
	"strconv"
	"unicode/utf16"
	"unicode/utf8"
)

// BridgeDocument contains either native buffer text (possibly empty) or a shared draft reference.
type BridgeDocument struct {
	Path     string  `json:"path"`
	Text     *string `json:"text,omitempty"`
	Revision uint64  `json:"revision,omitempty,string"`
}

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
		seen := make(map[string]struct{}, len(input))
		var total int64
		for _, encoded := range input {
			document, err := bridgeSnapshotDocument(encoded)
			if err != nil {
				return BridgeResult{}, err
			}
			path := filepath.Clean(document.Path)
			if _, duplicate := seen[path]; duplicate {
				return BridgeResult{}, errors.New("duplicate snapshot path")
			}
			seen[path] = struct{}{}
			if document.Text != nil {
				total += int64(len(*document.Text))
				if total > bridgeMaxBodyBytes {
					return BridgeResult{}, errors.New("snapshot exceeds bridge limit")
				}
			}
			result.Documents = append(result.Documents, document)
		}
	}
	return result, nil
}

func bridgeSnapshotDocument(encoded json.RawMessage) (BridgeDocument, error) {
	var fields map[string]*string
	// Strict decoding rejects duplicate member names and lossy Unicode replacements.
	if err := jsonv2.Unmarshal(encoded, &fields); err != nil || len(fields) != 2 || fields["path"] == nil {
		return BridgeDocument{}, errors.New("invalid snapshot document")
	}
	path := *fields["path"]
	if !filepath.IsAbs(path) || len(utf16.Encode([]rune(path))) > bridgeMaxSnapshotPathChars || hasControl(path) {
		return BridgeDocument{}, errors.New("invalid snapshot path")
	}
	if text := fields["text"]; text != nil {
		return BridgeDocument{Path: path, Text: text}, nil
	}
	if revision := fields["revision"]; revision != nil {
		n, err := strconv.ParseUint(*revision, 10, 64)
		if err == nil && n > 0 && strconv.FormatUint(n, 10) == *revision && filepath.Clean(path) == path {
			return BridgeDocument{Path: path, Revision: n}, nil
		}
	}
	return BridgeDocument{}, errors.New("invalid snapshot document")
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
