package hostmcp

import (
	"context"
	"encoding/json"
	"errors"
	"sort"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
	"github.com/google/jsonschema-go/jsonschema"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type toolEntry struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	InputSchema any    `json:"inputSchema"`
}

type content struct {
	Type     string `json:"type"`
	Text     string `json:"text,omitempty"`
	Data     []byte `json:"data,omitempty"`
	MIMEType string `json:"mimeType,omitempty"`
}

// HandleAuthorized checks the current execution before discovery and again before invocation.
func (m *Manager) HandleAuthorized(ctx context.Context, request executionipc.Request, authorize func(context.Context) error) (json.RawMessage, error) {
	ctx, stopAuthorityWatch, err := m.authorityContext(ctx)
	if err != nil {
		return nil, err
	}
	defer stopAuthorityWatch()
	g := m.acquire()
	if g == nil {
		return nil, executionipc.ErrUnavailable
	}
	defer g.active.Done()
	ctx, cancel := context.WithCancel(ctx)
	stop := context.AfterFunc(m.ctx, cancel)
	defer stop()
	defer cancel()
	if m.ctx.Err() != nil {
		return nil, executionipc.ErrUnavailable
	}
	if err := authorize(ctx); err != nil {
		return nil, err
	}
	switch request.Operation {
	case executionipc.MCPList:
		return g.list(ctx, request.Args)
	case executionipc.MCPCall:
		return g.call(ctx, request.Args, func(ctx context.Context) error {
			if err := authorize(ctx); err != nil {
				return err
			}
			m.mu.Lock()
			defer m.mu.Unlock()
			if m.current != g {
				return executionipc.ErrUnavailable
			}
			return ctx.Err()
		})
	default:
		return nil, executionipc.ErrUnavailable
	}
}

func (g *generation) list(ctx context.Context, args []string) (json.RawMessage, error) {
	if len(args) != 1 {
		return nil, executionipc.ErrInvalidArguments
	}
	id := args[0]
	server := g.servers[id]
	if server == nil {
		return nil, executionipc.ErrUnavailable
	}
	serverCtx, cancel := context.WithTimeout(ctx, serverTimeout(server.config))
	defer cancel()
	_, discovered, err := server.discoverTools(serverCtx)
	if err != nil {
		return nil, executionipc.ErrUnavailable
	}
	tools := make([]toolEntry, 0, len(discovered))
	for _, tool := range discovered {
		if allowedTool(server.config, tool.Name) {
			tools = append(tools, toolEntry{tool.Name, tool.Description, tool.InputSchema})
		}
	}
	sort.Slice(tools, func(i, j int) bool { return tools[i].Name < tools[j].Name })
	return json.Marshal(struct {
		Server string      `json:"server"`
		Tools  []toolEntry `json:"tools"`
	}{id, tools})
}

func (s *server) discoverTools(ctx context.Context) (*mcp.ClientSession, []*mcp.Tool, error) {
	session, reused, err := s.connect(ctx)
	if err != nil {
		return nil, nil, err
	}
	tools, err := collectTools(ctx, session)
	if err != nil && reused && (errors.Is(err, mcp.ErrConnectionClosed) || errors.Is(err, mcp.ErrSessionMissing)) {
		// Reconnect once when a cached session died (for example after Suspend/Resume)
		// before any side-effecting tool invocation occurs.
		session, err = s.reconnect(ctx, session)
		if err != nil {
			return nil, nil, err
		}
		tools, err = collectTools(ctx, session)
	}
	if err != nil {
		return nil, nil, err
	}
	return session, tools, nil
}

func collectTools(ctx context.Context, session *mcp.ClientSession) ([]*mcp.Tool, error) {
	var tools []*mcp.Tool
	names := make(map[string]struct{})
	for tool, err := range session.Tools(ctx, nil) {
		if err != nil {
			return nil, err
		}
		if _, duplicate := names[tool.Name]; duplicate {
			return nil, errors.New("MCP server returned duplicate tool names")
		}
		names[tool.Name] = struct{}{}
		tools = append(tools, tool)
	}
	return tools, nil
}

func (g *generation) call(ctx context.Context, args []string, authorize func(context.Context) error) (json.RawMessage, error) {
	if len(args) < 3 || args[1] != "--tool" || args[2] == "" {
		return nil, executionipc.ErrInvalidArguments
	}
	name := args[2]
	server := g.servers[args[0]]
	if server == nil || !allowedTool(server.config, name) {
		return nil, executionipc.ErrUnavailable
	}
	serverCtx, cancel := context.WithTimeout(ctx, serverTimeout(server.config))
	defer cancel()
	session, tools, err := server.discoverTools(serverCtx)
	if err != nil {
		return nil, executionipc.ErrUnavailable
	}
	for _, tool := range tools {
		if tool.Name != name {
			continue
		}
		schema, err := json.Marshal(tool.InputSchema)
		if err != nil {
			return nil, executionipc.ErrUnavailable
		}
		parameters := args[3:]
		if len(parameters)%2 != 0 {
			return nil, executionipc.ErrInvalidArguments
		}
		var canonical []string
		if len(parameters) == 2 && parameters[0] == "--args" {
			canonical = parameters
		} else {
			for i := 0; i < len(parameters); i += 2 {
				key := parameters[i]
				if !strings.HasPrefix(key, "--") || len(key) == 2 || strings.Contains(key, "=") || key == "--tool" || key == "--args" {
					return nil, executionipc.ErrInvalidArguments
				}
				canonical = append(canonical, key[2:]+"="+parameters[i+1])
			}
		}
		arguments, err := toolcli.Arguments(canonical, schema, nil)
		if err != nil {
			return nil, executionipc.ErrInvalidArguments
		}
		var definition jsonschema.Schema
		if err := json.Unmarshal(schema, &definition); err != nil {
			return nil, executionipc.ErrUnavailable
		}
		resolved, err := definition.Resolve(nil) // No remote schema loading.
		if err != nil {
			return nil, executionipc.ErrUnavailable
		}
		if err := resolved.Validate(arguments); err != nil {
			return nil, executionipc.ErrInvalidArguments
		}
		if serverCtx.Err() != nil {
			return nil, executionipc.ErrUnavailable
		}
		if err := authorize(serverCtx); err != nil {
			return nil, err
		}
		result, err := session.CallTool(serverCtx, &mcp.CallToolParams{Name: name, Arguments: arguments})
		if err != nil {
			// The server may already have acted. Do not reconnect and replay.
			return json.RawMessage(`{"issue":"` + toolcli.ToolResultUnknown + `"}`), nil
		}
		return encodeResult(result)
	}
	return nil, executionipc.ErrUnavailable
}

func serverTimeout(server *protocol.McpServer) time.Duration {
	if server.GetTimeoutSeconds() == 0 {
		return requestTimeout
	}
	return time.Duration(server.GetTimeoutSeconds()) * time.Second
}

func allowedTool(server *protocol.McpServer, name string) bool {
	if len(server.GetIncludeTools()) > 0 {
		included := false
		for _, tool := range server.GetIncludeTools() {
			if tool == name {
				included = true
				break
			}
		}
		if !included {
			return false
		}
	}
	for _, tool := range server.GetExcludeTools() {
		if tool == name {
			return false
		}
	}
	return true
}

func encodeResult(result *mcp.CallToolResult) (json.RawMessage, error) {
	contents := make([]content, 0, len(result.Content))
	for _, item := range result.Content {
		switch value := item.(type) {
		case *mcp.TextContent:
			contents = append(contents, content{Type: "text", Text: value.Text})
		case *mcp.ImageContent:
			contents = append(contents, binary(value.Data, value.MIMEType))
		case *mcp.AudioContent:
			contents = append(contents, binary(value.Data, value.MIMEType))
		case *mcp.EmbeddedResource:
			if value.Resource == nil {
				return nil, errors.New("invalid embedded resource result")
			}
			if value.Resource.Blob != nil {
				contents = append(contents, binary(value.Resource.Blob, value.Resource.MIMEType))
			} else {
				contents = append(contents, content{Type: "text", Text: value.Resource.Text})
			}
		case *mcp.ResourceLink:
			// A link is output, not authority to fetch a resource.
			contents = append(contents, content{Type: "text", Text: value.URI})
		default:
			return nil, errors.New("unsupported MCP result content")
		}
	}
	if len(contents) == 0 && result.StructuredContent != nil {
		data, err := json.Marshal(result.StructuredContent)
		if err != nil {
			return nil, errors.New("invalid structured MCP result")
		}
		contents = append(contents, content{Type: "text", Text: string(data)})
	}
	return json.Marshal(struct {
		Contents []content `json:"contents"`
		Error    bool      `json:"error"`
	}{Contents: contents, Error: result.IsError})
}

func binary(data []byte, mimeType string) content {
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}
	return content{Type: "binary", Data: data, MIMEType: mimeType}
}
