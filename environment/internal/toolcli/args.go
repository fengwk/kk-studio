// Package toolcli parses tool arguments and renders tool results for kk-cli and the host MCP services.
package toolcli

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"path/filepath"
	"strconv"
	"strings"
	"unicode"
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
// It accepts named flags or --args JSON; file references are read locally.
func NormalizeArguments(args []string, stdin io.Reader, readFile FileReader) ([]string, error) {
	result := make([]string, 0, len(args))
	seen := make(map[string]bool)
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
			if _, err := parseJSONObject(value); err != nil {
				return nil, err
			}
			return []string{"--args", value}, nil
		}
		if strings.HasPrefix(arg, "--") {
			keyval := strings.TrimPrefix(arg, "--")
			key, value, hasValue := strings.Cut(keyval, "=")
			if !namedArgument(key) {
				return nil, errors.New("invalid tool argument flag; use --args for reserved or non-flag field names")
			}
			if seen[key] {
				return nil, errors.New("duplicate tool argument")
			}
			seen[key] = true
			if !hasValue {
				if i+1 >= len(args) || strings.HasPrefix(args[i+1], "--") {
					return nil, errors.New("tool argument flag requires a value")
				}
				i++
				value = args[i]
			}
			if strings.HasPrefix(value, "@") {
				if value == "@" {
					return nil, errors.New("tool argument file path is empty; use --args for literal @")
				}
				if readFile == nil {
					return nil, errors.New("file arguments are unavailable")
				}
				data, err := readFile(strings.TrimPrefix(value, "@"))
				if err != nil {
					return nil, errors.New("could not read tool argument file")
				}
				value = string(data)
			}
			if !utf8.ValidString(value) {
				return nil, errors.New("tool argument must be UTF-8 text")
			}
			result = append(result, key+"="+value)
			continue
		}
		return nil, errors.New("tool arguments must use --FIELD VALUE, --FIELD=VALUE or --args")
	}
	return result, nil
}

// NormalizePluginArguments preserves explicit @path references and returns their local paths
// separately for daemon-side schema resolution. The daemon reads text for a string parameter
// and uploads the original for an eligible non-string parameter.
func NormalizePluginArguments(args []string, stdin io.Reader) ([]string, map[string]string, error) {
	canonical := make([]string, 0, len(args))
	files := make(map[string]string)
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--args" {
			if len(canonical) != 0 || len(files) != 0 {
				return nil, nil, errors.New("--args must be the only argument source")
			}
			result, err := NormalizeArguments(args[i:], stdin, nil)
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

// Arguments converts a canonical vector into a JSON object. Only unambiguous scalar
// types are inferred for named arguments. Explicit JSON types are not coerced.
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
		return parseJSONObject(value)
	}
	result := make(map[string]any, len(args))
	for _, arg := range args {
		key, value, ok := strings.Cut(arg, "=")
		if !ok || !namedArgument(key) {
			return nil, errors.New("canonical tool arguments must use key=value with a valid flag name")
		}
		if !utf8.ValidString(value) {
			return nil, errors.New("tool argument must be UTF-8 text")
		}
		if _, duplicate := result[key]; duplicate {
			return nil, errors.New("duplicate tool argument")
		}
		property, declared := properties[key]
		if !declared {
			result[key] = value
			continue
		}
		converted, err := scalarType(property).convert(value)
		if err != nil {
			return nil, err
		}
		result[key] = converted
	}
	return result, nil
}

func namedArgument(key string) bool {
	return key != "" && key != "args" && key != "tool" && !strings.HasPrefix(key, "-") &&
		utf8.ValidString(key) && strings.IndexFunc(key, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r)
	}) < 0
}

func schemaProperties(schema json.RawMessage) (map[string]json.RawMessage, error) {
	var decoded struct {
		Properties map[string]json.RawMessage `json:"properties"`
	}
	if len(schema) != 0 && json.Unmarshal(schema, &decoded) != nil {
		return nil, errors.New("invalid tool input schema")
	}
	return decoded.Properties, nil
}

type scalarKind struct {
	kind     string
	nullable bool
}

func scalarType(raw json.RawMessage) scalarKind {
	var property map[string]json.RawMessage
	if json.Unmarshal(raw, &property) != nil || property["$ref"] != nil || property["allOf"] != nil ||
		property["not"] != nil || property["if"] != nil || property["const"] != nil {
		return scalarKind{}
	}
	if property["anyOf"] != nil || property["oneOf"] != nil {
		if property["type"] != nil || property["enum"] != nil || (property["anyOf"] != nil && property["oneOf"] != nil) {
			return scalarKind{}
		}
		exclusive := property["oneOf"] != nil
		union := property["anyOf"]
		if exclusive {
			union = property["oneOf"]
		}
		var branches []json.RawMessage
		if json.Unmarshal(union, &branches) != nil || len(branches) == 0 {
			return scalarKind{}
		}
		return mergeScalars(branches, scalarType, exclusive)
	}
	if rawType := property["type"]; rawType != nil {
		var kinds []json.RawMessage
		if json.Unmarshal(rawType, &kinds) == nil {
			return mergeScalars(kinds, declaredScalar, false)
		}
		return declaredScalar(rawType)
	}
	var values []json.RawMessage
	if json.Unmarshal(property["enum"], &values) == nil && len(values) > 0 {
		for _, value := range values {
			if value[0] != '"' {
				return scalarKind{}
			}
		}
		return scalarKind{kind: "string"}
	}
	return scalarKind{}
}

func declaredScalar(raw json.RawMessage) scalarKind {
	var kind string
	if json.Unmarshal(raw, &kind) == nil {
		switch kind {
		case "string", "integer", "number", "boolean":
			return scalarKind{kind: kind}
		case "null":
			return scalarKind{kind: "null", nullable: true}
		}
	}
	return scalarKind{}
}

func mergeScalars(branches []json.RawMessage, parse func(json.RawMessage) scalarKind, exclusive bool) scalarKind {
	result := scalarKind{kind: "null"}
	for _, raw := range branches {
		branch := parse(raw)
		if branch.kind == "" || (exclusive && result.nullable && branch.nullable) {
			return scalarKind{}
		}
		result.nullable = result.nullable || branch.nullable
		if branch.kind == "null" {
			continue
		}
		switch {
		case result.kind == "null":
			result.kind = branch.kind
		case exclusive:
			return scalarKind{} // Overlapping oneOf branches need explicit JSON.
		case result.kind == branch.kind:
		case (result.kind == "integer" && branch.kind == "number") || (result.kind == "number" && branch.kind == "integer"):
			result.kind = "number"
		default:
			return scalarKind{}
		}
	}
	return result
}

func (scalar scalarKind) convert(value string) (any, error) {
	if scalar.kind == "string" {
		return value, nil
	}
	if scalar.kind == "" {
		return nil, errors.New("ambiguous or complex tool argument; use --args JSON")
	}
	value = strings.Trim(value, " \t\r\n")
	if scalar.nullable && value == "null" {
		return nil, nil
	}
	switch scalar.kind {
	case "boolean":
		if value == "true" || value == "false" {
			return value == "true", nil
		}
	case "integer", "number":
		// Do not parse through a float or accept a valid prefix of malformed JSON.
		if len(value) > 0 && strings.ContainsRune("-0123456789", rune(value[0])) && json.Valid([]byte(value)) {
			if scalar.kind == "number" {
				return json.Number(value), nil
			}
			if isIntegral(value) {
				if n, err := strconv.ParseInt(value, 10, 64); err == nil {
					return n, nil
				}
				return json.Number(value), nil
			}
		}
	}
	return nil, fmt.Errorf("tool argument requires a JSON %s literal; use --args for explicit JSON", scalar.kind)
}

// isIntegral checks a valid JSON number without rounding or expanding its exponent.
func isIntegral(value string) bool {
	mantissa, exponent, _ := strings.Cut(strings.ToLower(value), "e")
	whole, fraction, _ := strings.Cut(strings.TrimPrefix(mantissa, "-"), ".")
	digits := whole + fraction
	trimmed := strings.TrimRight(digits, "0")
	if trimmed == "" {
		return true
	}
	minimum := len(fraction) - (len(digits) - len(trimmed))
	if exponent == "" {
		return minimum <= 0
	}
	n, err := strconv.Atoi(exponent)
	if err != nil {
		return exponent[0] != '-' // A valid exponent outside int range exceeds any mantissa length.
	}
	return n >= minimum
}

func parseJSONObject(value string) (map[string]any, error) {
	invalid := errors.New("--args requires one UTF-8 JSON object")
	if !utf8.ValidString(value) || !json.Valid([]byte(value)) || !strings.HasPrefix(strings.TrimLeft(value, " \t\r\n"), "{") {
		return nil, invalid
	}
	decoder := json.NewDecoder(strings.NewReader(value))
	decoder.UseNumber()
	parsed, err := uniqueJSONValue(decoder)
	if err != nil {
		return nil, err
	}
	return parsed.(map[string]any), nil
}

// The caller validates JSON syntax first (including depth and trailing data).
// Walk object members explicitly rather than letting Decode overwrite duplicate keys.
func uniqueJSONValue(decoder *json.Decoder) (any, error) {
	token, _ := decoder.Token()
	switch token {
	case json.Delim('{'):
		object := make(map[string]any)
		for decoder.More() {
			key, _ := decoder.Token()
			name := key.(string)
			if _, exists := object[name]; exists {
				return nil, errors.New("duplicate tool argument key in --args JSON")
			}
			value, err := uniqueJSONValue(decoder)
			if err != nil {
				return nil, err
			}
			object[name] = value
		}
		_, _ = decoder.Token()
		return object, nil
	case json.Delim('['):
		array := []any{}
		for decoder.More() {
			value, err := uniqueJSONValue(decoder)
			if err != nil {
				return nil, err
			}
			array = append(array, value)
		}
		_, _ = decoder.Token()
		return array, nil
	default:
		return token, nil
	}
}

// TargetTool splits the required target.tool identifier.
func TargetTool(value string) (target, tool string, err error) {
	separator := strings.LastIndex(value, ".")
	if separator <= 0 || separator == len(value)-1 {
		return "", "", fmt.Errorf("expected target.tool")
	}
	return value[:separator], value[separator+1:], nil
}
