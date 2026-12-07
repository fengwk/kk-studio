package hostmcp

import (
	"context"
	"encoding/json"
	"errors"
	"sort"
	"strings"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/toolcli"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type toolEntry struct {
	Target      string `json:"target"`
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

// Handle uses the configured Studio authority for admission and continuously watches it for expiry.
func (m *Manager) Handle(ctx context.Context, request executionipc.Request) (json.RawMessage, error) {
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
	ctx, cancel := context.WithTimeout(ctx, requestTimeout)
	stop := context.AfterFunc(m.ctx, cancel)
	defer stop()
	defer cancel()
	if m.ctx.Err() != nil {
		return nil, executionipc.ErrUnavailable
	}
	switch request.Operation {
	case executionipc.MCPList:
		return g.list(ctx, request.Args)
	case executionipc.MCPCall:
		return g.call(ctx, request.Args)
	default:
		return nil, executionipc.ErrUnavailable
	}
}

func (g *generation) list(ctx context.Context, args []string) (json.RawMessage, error) {
	if len(args) > 1 {
		return nil, executionipc.ErrInvalidArguments
	}
	ids := make([]string, 0, len(g.servers))
	for id := range g.servers {
		if len(args) == 0 || args[0] == id {
			ids = append(ids, id)
		}
	}
	sort.Strings(ids)
	tools := make([]toolEntry, 0)
	for _, id := range ids {
		session, err := g.servers[id].connect(ctx)
		if err != nil {
			return nil, executionipc.ErrUnavailable
		}
		for tool, err := range session.Tools(ctx, nil) {
			if err != nil {
				return nil, executionipc.ErrUnavailable
			}
			tools = append(tools, toolEntry{id, tool.Name, tool.Description, tool.InputSchema})
		}
	}
	return json.Marshal(struct {
		Tools []toolEntry `json:"tools"`
	}{tools})
}

func (g *generation) call(ctx context.Context, args []string) (json.RawMessage, error) {
	if len(args) == 0 {
		return nil, executionipc.ErrInvalidArguments
	}
	target := args[0]
	id := ""
	for candidate := range g.servers {
		if len(candidate) > len(id) && strings.HasPrefix(target, candidate+".") {
			id = candidate
		}
	}
	if id == "" || len(target) == len(id)+1 {
		return nil, executionipc.ErrUnavailable
	}
	name := target[len(id)+1:]
	session, err := g.servers[id].connect(ctx)
	if err != nil {
		return nil, executionipc.ErrUnavailable
	}
	for tool, err := range session.Tools(ctx, nil) {
		if err != nil {
			return nil, executionipc.ErrUnavailable
		}
		if tool.Name != name {
			continue
		}
		schema, err := json.Marshal(tool.InputSchema)
		if err != nil {
			return nil, executionipc.ErrUnavailable
		}
		arguments, err := toolcli.Arguments(args[1:], schema, nil)
		if err != nil {
			return nil, executionipc.ErrInvalidArguments
		}
		if ctx.Err() != nil {
			return nil, executionipc.ErrUnavailable
		}
		result, err := session.CallTool(ctx, &mcp.CallToolParams{Name: name, Arguments: arguments})
		if err != nil {
			// The server may already have acted. Do not reconnect and replay.
			return json.RawMessage(`{"issue":"` + toolcli.ToolResultUnknown + `"}`), nil
		}
		return encodeResult(result)
	}
	return nil, executionipc.ErrUnavailable
}

func encodeResult(result *mcp.CallToolResult) (json.RawMessage, error) {
	if result.IsError {
		return json.RawMessage(`{"error":true}`), nil
	}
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
	}{Contents: contents})
}

func binary(data []byte, mimeType string) content {
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}
	return content{Type: "binary", Data: data, MIMEType: mimeType}
}
