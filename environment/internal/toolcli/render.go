package toolcli

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"mime"
	"path/filepath"
	"sort"
	"strings"
)

const LongTextLimit = 64 << 10

// listedTool mirrors the MCP/plugin list wire representation.
type listedTool struct {
	FileParameters []string        `json:"fileParameters"`
	Name           string          `json:"name"`
	Description    string          `json:"description"`
	InputSchema    json.RawMessage `json:"inputSchema"`
}

// RenderList emits deterministic TypeScript-style signatures, descriptions, and (when
// requested) complete argument documentation from the wire tool list.
func RenderList(result json.RawMessage, allParameters bool) (string, error) {
	var wire struct {
		Tools []listedTool `json:"tools"`
	}
	if err := json.Unmarshal(result, &wire); err != nil || wire.Tools == nil {
		return "", errors.New("invalid tool list result")
	}
	sort.Slice(wire.Tools, func(i, j int) bool {
		if wire.Tools[i].Name != wire.Tools[j].Name {
			return wire.Tools[i].Name < wire.Tools[j].Name
		}
		if wire.Tools[i].Description != wire.Tools[j].Description {
			return wire.Tools[i].Description < wire.Tools[j].Description
		}
		return string(wire.Tools[i].InputSchema) < string(wire.Tools[j].InputSchema)
	})
	var output strings.Builder
	for index, tool := range wire.Tools {
		if tool.Name == "" || len(tool.InputSchema) == 0 || !json.Valid(tool.InputSchema) {
			return "", errors.New("invalid tool list entry")
		}
		var schema map[string]json.RawMessage
		if json.Unmarshal(tool.InputSchema, &schema) != nil || schema == nil {
			return "", errors.New("invalid tool input schema")
		}
		if index > 0 {
			output.WriteByte('\n')
		}
		properties, required, err := objectProperties(schema)
		if err != nil {
			return "", errors.New("invalid tool input schema")
		}
		output.WriteString(tool.Name)
		output.WriteByte('(')
		writeParameters(&output, properties, required, allParameters)
		output.WriteString("): Promise<unknown>\n")
		output.WriteString("  ")
		output.WriteString(strings.TrimSpace(tool.Description))
		output.WriteByte('\n')
		if len(tool.FileParameters) > 0 {
			output.WriteString("  File inputs: --" + strings.Join(tool.FileParameters, " @path, --") + " @path\n")
		}
		optional := optionalNames(properties, required)
		folded := len(optional) > 2 && !allParameters
		for _, name := range sortedPropertyNames(properties) {
			if folded && !required[name] {
				continue
			}
			writeParameterDoc(&output, name, properties[name], required[name])
		}
		if folded {
			output.WriteString("  Optional parameters folded (use --all-parameters): ")
			output.WriteString(strings.Join(optional, ", "))
			output.WriteByte('\n')
		}
	}
	return strings.TrimSuffix(output.String(), "\n"), nil
}

type schemaProperty struct {
	Schema      map[string]json.RawMessage
	Description string
}

func objectProperties(schema map[string]json.RawMessage) (map[string]schemaProperty, map[string]bool, error) {
	properties := make(map[string]schemaProperty)
	if raw := schema["properties"]; len(raw) != 0 {
		var values map[string]json.RawMessage
		if err := json.Unmarshal(raw, &values); err != nil || values == nil {
			return nil, nil, errors.New("invalid properties")
		}
		for name, rawProperty := range values {
			var property map[string]json.RawMessage
			if json.Unmarshal(rawProperty, &property) != nil || property == nil {
				return nil, nil, errors.New("invalid property")
			}
			var description string
			_ = json.Unmarshal(property["description"], &description)
			properties[name] = schemaProperty{Schema: property, Description: description}
		}
	}
	required := make(map[string]bool)
	if raw := schema["required"]; len(raw) != 0 {
		var names []string
		if err := json.Unmarshal(raw, &names); err != nil {
			return nil, nil, errors.New("invalid required properties")
		}
		for _, name := range names {
			if _, ok := properties[name]; ok {
				required[name] = true
			}
		}
	}
	return properties, required, nil
}

func writeParameters(output *strings.Builder, properties map[string]schemaProperty, required map[string]bool, all bool) {
	names := sortedPropertyNames(properties)
	optional := optionalNames(properties, required)
	folded := len(optional) > 2 && !all
	first := true
	for _, name := range names {
		if folded && !required[name] {
			continue
		}
		if !first {
			output.WriteString(", ")
		}
		first = false
		output.WriteString(name)
		if !required[name] {
			output.WriteByte('?')
		}
		output.WriteString(": ")
		output.WriteString(schemaType(properties[name].Schema))
	}
	if folded {
		if !first {
			output.WriteString(", ")
		}
		output.WriteString("options?: Record<string, unknown>")
	}
}

func writeParameterDoc(output *strings.Builder, name string, property schemaProperty, required bool) {
	output.WriteString("  - ")
	output.WriteString(name)
	if !required {
		output.WriteString(" (optional)")
	}
	output.WriteString(": ")
	output.WriteString(schemaType(property.Schema))
	if property.Description != "" {
		output.WriteString(" — ")
		output.WriteString(strings.TrimSpace(property.Description))
	}
	output.WriteByte('\n')
}

func sortedPropertyNames(properties map[string]schemaProperty) []string {
	names := make([]string, 0, len(properties))
	for name := range properties {
		names = append(names, name)
	}
	sort.Strings(names)
	return names
}

func optionalNames(properties map[string]schemaProperty, required map[string]bool) []string {
	var names []string
	for _, name := range sortedPropertyNames(properties) {
		if !required[name] {
			names = append(names, name)
		}
	}
	return names
}

func schemaType(schema map[string]json.RawMessage) string {
	if raw := schema["const"]; len(raw) > 0 {
		return literalType(raw)
	}
	if raw := schema["enum"]; len(raw) > 0 {
		var values []json.RawMessage
		if json.Unmarshal(raw, &values) == nil {
			literals := make([]string, 0, len(values))
			for _, value := range values {
				literals = append(literals, literalType(value))
			}
			return strings.Join(literals, " | ")
		}
	}
	for _, key := range []string{"oneOf", "anyOf"} {
		if raw := schema[key]; len(raw) > 0 {
			return schemaTypes(raw, " | ")
		}
	}
	if raw := schema["allOf"]; len(raw) > 0 {
		return schemaTypes(raw, " & ")
	}
	if raw := schema["type"]; len(raw) > 0 {
		var kind string
		if json.Unmarshal(raw, &kind) == nil {
			switch kind {
			case "string":
				return "string"
			case "number", "integer":
				return "number"
			case "boolean":
				return "boolean"
			case "null":
				return "null"
			case "array":
				item := "unknown"
				if rawItems := schema["items"]; len(rawItems) > 0 {
					var items map[string]json.RawMessage
					if json.Unmarshal(rawItems, &items) == nil && items != nil {
						item = schemaType(items)
					}
				}
				if strings.Contains(item, " | ") || strings.Contains(item, " & ") {
					item = "(" + item + ")"
				}
				return item + "[]"
			case "object":
				return objectType(schema)
			}
		}
		var kinds []string
		if json.Unmarshal(raw, &kinds) == nil {
			parts := make([]string, 0, len(kinds))
			for _, kind := range kinds {
				variant := make(map[string]json.RawMessage, len(schema))
				for key, value := range schema {
					variant[key] = value
				}
				encoded, _ := json.Marshal(kind)
				variant["type"] = encoded
				parts = append(parts, schemaType(variant))
			}
			return strings.Join(parts, " | ")
		}
	}
	if len(schema["properties"]) > 0 || len(schema["additionalProperties"]) > 0 {
		return objectType(schema)
	}
	return "unknown"
}

func schemaTypes(raw json.RawMessage, separator string) string {
	var schemas []map[string]json.RawMessage
	if json.Unmarshal(raw, &schemas) != nil || len(schemas) == 0 {
		return "unknown"
	}
	parts := make([]string, 0, len(schemas))
	for _, schema := range schemas {
		parts = append(parts, schemaType(schema))
	}
	return strings.Join(parts, separator)
}

func objectType(schema map[string]json.RawMessage) string {
	properties, required, err := objectProperties(schema)
	if err != nil {
		return "Record<string, unknown>"
	}
	var parts []string
	for _, name := range sortedPropertyNames(properties) {
		property := properties[name]
		optionalMark := ""
		if !required[name] {
			optionalMark = "?"
		}
		parts = append(parts, fmt.Sprintf("%s%s: %s", quoteProperty(name), optionalMark, schemaType(property.Schema)))
	}
	if raw := schema["additionalProperties"]; len(raw) > 0 && string(raw) != "false" {
		var allowed bool
		if json.Unmarshal(raw, &allowed) != nil || allowed {
			valueType := "unknown"
			var child map[string]json.RawMessage
			if json.Unmarshal(raw, &child) == nil && child != nil {
				valueType = schemaType(child)
			}
			parts = append(parts, "[key: string]: "+valueType)
		}
	}
	if len(parts) == 0 {
		if raw := schema["additionalProperties"]; string(raw) == "false" {
			return "{}"
		}
		return "Record<string, unknown>"
	}
	return "{ " + strings.Join(parts, "; ") + " }"
}

func quoteProperty(name string) string {
	if name != "" && (name[0] == '_' || name[0] == '$' || name[0] >= 'a' && name[0] <= 'z' || name[0] >= 'A' && name[0] <= 'Z') {
		valid := true
		for _, char := range name[1:] {
			if !(char == '_' || char == '$' || char >= 'a' && char <= 'z' || char >= 'A' && char <= 'Z' || char >= '0' && char <= '9') {
				valid = false
				break
			}
		}
		if valid {
			return name
		}
	}
	encoded, _ := json.Marshal(name)
	return string(encoded)
}

func literalType(raw json.RawMessage) string {
	var value string
	if json.Unmarshal(raw, &value) == nil {
		encoded, _ := json.Marshal(value)
		return string(encoded)
	}
	if string(raw) == "true" || string(raw) == "false" || string(raw) == "null" || json.Valid(raw) {
		return string(raw)
	}
	return "unknown"
}

// RenderCall returns plain text with one output per line. A failed call returns a *ToolError
// carrying the tool-supplied explanation or the Studio issue.
func RenderCall(result json.RawMessage) (string, error) {
	var envelope struct {
		Issue    json.RawMessage   `json:"issue"`
		Contents []json.RawMessage `json:"contents"`
		Error    *bool             `json:"error"`
	}
	if json.Unmarshal(result, &envelope) != nil {
		return "", errors.New("invalid tool call result")
	}
	if len(envelope.Issue) > 0 {
		var issue string
		if json.Unmarshal(envelope.Issue, &issue) != nil || issue == "" {
			return "", errors.New("invalid tool call result")
		}
		return "", &ToolError{Issue: issue}
	}
	if envelope.Error == nil || envelope.Contents == nil {
		return "", errors.New("invalid tool call result")
	}
	lines := make([]string, 0, len(envelope.Contents))
	for _, raw := range envelope.Contents {
		var entry struct {
			Type string `json:"type"`
			Text string `json:"text"`
		}
		if json.Unmarshal(raw, &entry) != nil || entry.Type != "text" {
			return "", errors.New("invalid tool result content")
		}
		lines = append(lines, entry.Text)
	}
	text := strings.Join(lines, "\n")
	if *envelope.Error {
		if text == "" {
			text = "tool execution failed"
		}
		return "", &ToolError{Issue: text}
	}
	return text, nil
}

// ToolError reports a failed tool call with the explanation shown to the caller.
type ToolError struct{ Issue string }

func (e *ToolError) Error() string { return e.Issue }

const ToolResultUnknown = "tool result is unknown; call was not retried"

type materializedContent struct {
	Type     string `json:"type"`
	Text     string `json:"text"`
	Data     string `json:"data"`
	MIMEType string `json:"mimeType"`
}

// Materialize replaces binary content and long UTF-8 text with text entries containing only
// the path returned by write. An issue is returned unchanged; other envelope fields such as
// error are preserved.
func Materialize(result json.RawMessage, write func(content []byte, suffix string) (string, error)) (json.RawMessage, error) {
	var envelope map[string]json.RawMessage
	if json.Unmarshal(result, &envelope) != nil || envelope == nil {
		return nil, errors.New("invalid tool result")
	}
	if issueRaw, exists := envelope["issue"]; exists {
		var issue string
		if json.Unmarshal(issueRaw, &issue) != nil || issue == "" {
			return nil, errors.New("invalid tool issue")
		}
		return result, nil
	}
	var failed *bool
	rawError, exists := envelope["error"]
	if !exists || json.Unmarshal(rawError, &failed) != nil || failed == nil {
		return nil, errors.New("invalid tool error field")
	}
	if write == nil {
		return nil, errors.New("a Temp materializer is required")
	}
	contentsRaw, exists := envelope["contents"]
	if !exists {
		return nil, errors.New("tool result has no contents")
	}
	var contents []json.RawMessage
	if json.Unmarshal(contentsRaw, &contents) != nil || contents == nil {
		return nil, errors.New("invalid tool result contents")
	}
	// Validate the entire batch before reserving any Temp space.
	type pendingWrite struct {
		index  int
		data   []byte
		suffix string
	}
	var pending []pendingWrite
	for i, raw := range contents {
		var item materializedContent
		if json.Unmarshal(raw, &item) != nil {
			return nil, errors.New("invalid tool result content")
		}
		var data []byte
		suffix := ""
		switch item.Type {
		case "text":
			data = []byte(item.Text)
			if len(data) <= LongTextLimit {
				continue
			}
			suffix = ".txt"
		case "binary":
			decoded, err := base64.StdEncoding.Strict().DecodeString(item.Data)
			if err != nil || item.MIMEType == "" {
				return nil, errors.New("invalid binary tool content")
			}
			data = decoded
			suffix = mimeSuffix(item.MIMEType)
		default:
			return nil, errors.New("unsupported tool result content")
		}
		pending = append(pending, pendingWrite{i, data, suffix})
	}
	for _, file := range pending {
		path, err := write(file.data, file.suffix)
		if err != nil || path == "" {
			return nil, errors.New("could not materialize tool result content")
		}
		pathContent, err := json.Marshal(map[string]string{"type": "text", "text": path})
		if err != nil {
			return nil, errors.New("could not render materialized tool content")
		}
		contents[file.index] = pathContent
	}
	updated, err := json.Marshal(contents)
	if err != nil {
		return nil, errors.New("could not render materialized tool result")
	}
	envelope["contents"] = updated
	out, err := json.Marshal(envelope)
	if err != nil {
		return nil, errors.New("could not render materialized tool result")
	}
	return out, nil
}

func mimeSuffix(value string) string {
	mediaType, _, _ := mime.ParseMediaType(value)
	extensions, _ := mime.ExtensionsByType(mediaType)
	if len(extensions) == 0 {
		return ".bin"
	}
	sort.Strings(extensions)
	for _, extension := range extensions {
		if filepath.Ext(extension) == extension && strings.HasPrefix(extension, ".") {
			return extension
		}
	}
	return ".bin"
}
