package config

import (
	"fmt"
	"regexp"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const maxEnvironmentConfigVersion int64 = 1<<53 - 1

var lspServerID = regexp.MustCompile(`^[A-Za-z0-9_.-]+$`)

// EnvironmentConfigError reports a stable field and rule code without echoing configuration values.
type EnvironmentConfigError struct {
	Code  string
	Field string
}

func (e *EnvironmentConfigError) Error() string { return fmt.Sprintf("%s is invalid", e.Field) }

// CanonicalConfiguration clones and normalizes the fields owned by foundation configuration.
func CanonicalConfiguration(input *protocol.DaemonConfiguration) *protocol.DaemonConfiguration {
	if input == nil {
		return nil
	}
	wire := proto.Clone(input).(*protocol.DaemonConfiguration)
	if proxy, err := parseProxy(wire.ProxyUrl); err == nil {
		wire.ProxyUrl = proxy
	}
	return wire
}

// BuildEnvironmentConfig validates a foundation snapshot and creates a candidate over base paths.
func BuildEnvironmentConfig(base DaemonConfig, version int64, input *protocol.DaemonConfiguration) (DaemonConfig, error) {
	if version < 0 || version > maxEnvironmentConfigVersion {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "INVALID_VERSION", Field: "version"}
	}
	if input == nil || len(input.ProtoReflect().GetUnknown()) != 0 {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "config"}
	}
	proxy, err := parseProxy(input.ProxyUrl)
	if err != nil {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "proxyUrl"}
	}
	bashSetting := input.BashExecutable
	if bashSetting != nil && (strings.TrimSpace(*bashSetting) == "" || hasControl(*bashSetting)) {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "bashExecutable"}
	}
	base.ConfigVersion = version
	base.BashExecutable = nil
	if bash, err := ResolveBash(bashSetting); err == nil {
		base.BashExecutable = &bash
	}
	base.BashExecutableSetting = cloneString(bashSetting)
	base.ProxyURL = proxy
	return base, nil
}

// BuildLSPConfiguration validates and normalizes the independent LSP capability settings.
func BuildLSPConfiguration(input *protocol.LspConfiguration) ([]LSPServerConfig, error) {
	if input == nil || len(input.ProtoReflect().GetUnknown()) != 0 {
		return nil, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "lsp"}
	}
	servers := make([]LSPServerConfig, 0, len(input.Servers))
	seen := make(map[string]struct{}, len(input.Servers))
	for _, server := range input.Servers {
		if server == nil || len(server.ProtoReflect().GetUnknown()) != 0 || !lspServerID.MatchString(server.GetId()) {
			return nil, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "lsp.servers"}
		}
		if _, exists := seen[server.GetId()]; exists {
			return nil, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "lsp.servers"}
		}
		candidate, err := snapshotLSPServer(server)
		if err != nil {
			return nil, err
		}
		seen[server.GetId()] = struct{}{}
		servers = append(servers, candidate)
	}
	return servers, nil
}

func snapshotLSPServer(server *protocol.LspServer) (LSPServerConfig, error) {
	fields := lspServerFields{id: server.GetId(), command: cloneStrings(server.Command), extensions: server.Extensions, rootMarkers: server.RootMarkers, firstMatchMarkers: server.FirstMatchMarkers, env: server.Env}
	fields.normalize()
	field := func(suffix string) string { return "lsp.servers." + server.GetId() + suffix }
	if violation := fields.check(); violation != lspServerOK {
		suffix := ""
		switch violation {
		case lspServerInvalidExtension:
			suffix = ".extensions"
		case lspServerInvalidMarker:
			suffix = ".markers"
		case lspServerInvalidEnvironment:
			suffix = ".env"
		case lspServerInvalidLists, lspServerOK:
		}
		return LSPServerConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: field(suffix)}
	}
	return LSPServerConfig{ID: fields.id, Command: fields.command, Extensions: fields.extensions, RootMarkers: fields.rootMarkers, FirstMatchMarkers: fields.firstMatchMarkers, Env: cloneStringMap(fields.env)}, nil
}

func cloneStrings(values []string) []string { return append([]string(nil), values...) }

func cloneStringMap(values map[string]string) map[string]string {
	if values == nil {
		return nil
	}
	copy := make(map[string]string, len(values))
	for key, value := range values {
		copy[key] = value
	}
	return copy
}

func cloneString(value *string) *string {
	if value == nil {
		return nil
	}
	copy := *value
	return &copy
}
