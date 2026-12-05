// Package toolcli contains client-side parsing and rendering shared by the K3 CLI and daemon wrappers.
package toolcli

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"path/filepath"
	"strconv"
	"strings"
	"unicode/utf8"
)

// ReadArgumentText bounds bytes read from a file or stdin before sending over IPC.
func ReadArgumentText(reader io.Reader) ([]byte, error) {
	const limit = 1 << 20 // Upper bound of the local execution request body.
	data, err := io.ReadAll(io.LimitReader(reader, limit+1))
	if err != nil || len(data) > limit || !utf8.Valid(data) {
		return nil, errors.New("tool argument input must be bounded UTF-8 text")
	}
	return data, nil
}

// FileReader reads a local text argument referenced by --key @path.
type FileReader func(path string) ([]byte, error)

// NormalizeArguments converts CLI flags into the canonical execution IPC vector.
// Canonical key=value and --args JSON forms are retained; file references are read locally.
func NormalizeArguments(args []string, stdin io.Reader, readFile FileReader) ([]string, error) {
	result := make([]string, 0, len(args))
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--args" {
			if i+1 >= len(args) || len(result) != 0 || i+2 != len(args) {
				return nil, errors.New("--args must be the only argument source and take one JSON object")
			}
			i++
			value := args[i]
			if value == "-" {
				if stdin == nil {
					return nil, errors.New("stdin is unavailable for --args -")
				}
				data, err := ReadArgumentText(stdin)
				if err != nil {
					return nil, errors.New("could not read JSON arguments from stdin")
				}
				value = string(data)
			}
			if !jsonObject([]byte(value)) {
				return nil, errors.New("--args requires a JSON object")
			}
			return []string{"--args", value}, nil
		}
		if strings.HasPrefix(arg, "--") {
			keyval := strings.TrimPrefix(arg, "--")
			key, value, hasValue := strings.Cut(keyval, "=")
			if key == "" || key == "args" {
				return nil, errors.New("invalid tool argument flag")
			}
			if !hasValue {
				if i+1 >= len(args) || strings.HasPrefix(args[i+1], "--") {
					return nil, errors.New("tool argument flag requires a value")
				}
				i++
				value = args[i]
			}
			if strings.HasPrefix(value, "@") {
				if readFile == nil {
					return nil, errors.New("file arguments are unavailable")
				}
				data, err := readFile(strings.TrimPrefix(value, "@"))
				if err != nil {
					return nil, errors.New("could not read tool argument file")
				}
				value = string(data)
			}
			result = append(result, key+"="+value)
			continue
		}
		if strings.HasPrefix(arg, "-") {
			return nil, errors.New("invalid tool argument")
		}
		if !strings.Contains(arg, "=") {
			return nil, errors.New("tool arguments must use key=value or --key value")
		}
		key, _, _ := strings.Cut(arg, "=")
		if key == "" {
			return nil, errors.New("tool argument name is empty")
		}
		result = append(result, arg)
	}
	return result, nil
}

// NormalizePluginArguments preserves explicit @path references and returns their local paths
// separately for daemon-side schema resolution. The original @path remains the value for string
// schema properties; only the daemon may convert eligible non-string arguments to file transfers.
func NormalizePluginArguments(args []string) ([]string, map[string]string, error) {
	canonical := make([]string, 0, len(args))
	files := make(map[string]string)
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--args" {
			if len(canonical) != 0 || len(files) != 0 {
				return nil, nil, errors.New("--args must be the only argument source")
			}
			result, err := NormalizeArguments(args[i:], nil, nil)
			return result, nil, err
		}
		if strings.HasPrefix(arg, "--") {
			keyval := strings.TrimPrefix(arg, "--")
			key, value, hasValue := strings.Cut(keyval, "=")
			if key == "" || key == "args" {
				return nil, nil, errors.New("invalid tool argument flag")
			}
			if !hasValue {
				if i+1 >= len(args) || strings.HasPrefix(args[i+1], "--") {
					return nil, nil, errors.New("tool argument flag requires a value")
				}
				i++
				value = args[i]
			}
			if strings.HasPrefix(value, "@") && len(value) > 1 {
				if _, exists := files[key]; exists {
					return nil, nil, errors.New("duplicate tool argument")
				}
				path, err := filepath.Abs(strings.TrimPrefix(value, "@"))
				if err != nil {
					return nil, nil, errors.New("invalid tool argument file path")
				}
				files[key] = filepath.Clean(path)
			}
			canonical = append(canonical, key+"="+value)
			continue
		}
		if strings.HasPrefix(arg, "-") {
			return nil, nil, errors.New("invalid tool argument")
		}
		if !strings.Contains(arg, "=") || strings.HasPrefix(arg, "=") {
			return nil, nil, errors.New("tool arguments must use key=value or --key value")
		}
		canonical = append(canonical, arg)
	}
	if len(files) == 0 {
		files = nil
	}
	return canonical, files, nil
}

// Arguments converts a canonical vector into a JSON object. Schema-declared strings remain
// strings even when their value resembles JSON; only non-string scalar fields are coerced.
func Arguments(args []string, schema json.RawMessage, stdin io.Reader) (map[string]any, error) {
	properties, err := schemaProperties(schema)
	if err != nil {
		return nil, err
	}
	if len(args) == 2 && args[0] == "--args" {
		value := args[1]
		if value == "-" {
			if stdin == nil {
				return nil, errors.New("stdin is unavailable")
			}
			data, readErr := ReadArgumentText(stdin)
			if readErr != nil {
				return nil, errors.New("could not read JSON arguments")
			}
			value = string(data)
		}
		if !jsonObject([]byte(value)) {
			return nil, errors.New("arguments must be a JSON object")
		}
		var object map[string]any
		decoder := json.NewDecoder(strings.NewReader(value))
		decoder.UseNumber()
		if err := decoder.Decode(&object); err != nil {
			return nil, errors.New("arguments must be a JSON object")
		}
		return object, nil
	}
	result := make(map[string]any, len(args))
	for _, arg := range args {
		key, value, ok := strings.Cut(arg, "=")
		if !ok || key == "" {
			return nil, errors.New("canonical tool arguments must use key=value")
		}
		if _, duplicate := result[key]; duplicate {
			return nil, errors.New("duplicate tool argument")
		}
		kind := properties[key]
		if kind == "string" {
			result[key] = value
			continue
		}
		result[key] = convertScalar(value, kind)
	}
	return result, nil
}

func convertScalar(value, kind string) any {
	var parsed any
	decoder := json.NewDecoder(bytes.NewBufferString(value))
	decoder.UseNumber()
	if decoder.Decode(&parsed) != nil || decoder.Decode(new(any)) != io.EOF {
		return value
	}
	switch v := parsed.(type) {
	case json.Number:
		if kind == "integer" {
			if n, err := strconv.ParseInt(string(v), 10, 64); err == nil {
				return n
			}
		}
		if kind == "number" || kind == "integer" {
			return v
		}
	case bool:
		if kind == "boolean" {
			return v
		}
	case nil:
		if kind != "" && kind != "string" {
			return nil
		}
	}
	return value
}

func schemaProperties(schema json.RawMessage) (map[string]string, error) {
	properties := make(map[string]string)
	if len(schema) == 0 {
		return properties, nil
	}
	var decoded struct {
		Properties map[string]struct {
			Type json.RawMessage   `json:"type"`
			Enum []json.RawMessage `json:"enum"`
		} `json:"properties"`
	}
	if err := json.Unmarshal(schema, &decoded); err != nil {
		return nil, errors.New("invalid tool input schema")
	}
	for key, property := range decoded.Properties {
		var kind string
		if json.Unmarshal(property.Type, &kind) != nil {
			var kinds []string
			if json.Unmarshal(property.Type, &kinds) == nil {
				for _, candidate := range kinds {
					if candidate == "string" {
						kind = candidate
						break
					}
					if candidate != "null" || kind == "" {
						kind = candidate
					}
				}
			}
		}
		// String enums without an explicit type are still textual values.
		if kind == "" && len(property.Enum) > 0 {
			allStrings := true
			for _, item := range property.Enum {
				var text string
				if json.Unmarshal(item, &text) != nil {
					allStrings = false
					break
				}
			}
			if allStrings {
				kind = "string"
			}
		}
		properties[key] = kind
	}
	return properties, nil
}

func jsonObject(data []byte) bool {
	var value map[string]json.RawMessage
	return json.Unmarshal(data, &value) == nil && value != nil
}

// TargetTool splits the required target.tool identifier.
func TargetTool(value string) (target, tool string, err error) {
	separator := strings.LastIndex(value, ".")
	if separator <= 0 || separator == len(value)-1 {
		return "", "", fmt.Errorf("expected target.tool")
	}
	return value[:separator], value[separator+1:], nil
}
