package protocol

import (
	"net/url"
	"strconv"
	"strings"
)

func validateDaemonConfig(c *DaemonConfiguration) error {
	if err := validateStudioURL(c.GetStudioUrl()); err != nil {
		return err
	}
	if c.BashExecutable != nil && (strings.TrimSpace(*c.BashExecutable) == "" || hasControl(*c.BashExecutable)) {
		return invalid("environmentConfig.config.bashExecutable is invalid")
	}
	if c.Lsp != nil && len(c.Lsp.Servers) == 0 {
		return invalid("environmentConfig.config.lsp.servers must declare at least one server")
	}
	if err := validateLSPServers(c.GetLsp().GetServers()); err != nil {
		return err
	}
	if c.ProxyUrl != nil && !validProxyURL(*c.ProxyUrl) {
		return invalid("environmentConfig.config.proxyUrl has invalid syntax")
	}
	if err := validateMCPServers(c.GetMcpServers()); err != nil {
		return err
	}
	if local := c.LocalAgent; local != nil && local.MaxConcurrentSessions != nil && (local.GetMaxConcurrentSessions() < 1 || local.GetMaxConcurrentSessions() > 128) {
		return invalid("environmentConfig.config.localAgent.maxConcurrentSessions must be in 1..128")
	}
	return nil
}

const (
	maxMCPServers       = 128
	maxMCPCommandParts  = 128
	maxMCPSecretEntries = 64
	maxMCPSecretKey     = 256
	maxMCPItem          = 4096
	maxMCPURL           = 2048
)

func validateMCPServers(servers []*McpServer) error {
	if len(servers) > maxMCPServers {
		return invalid("environmentConfig.config.mcpServers exceeds its limit")
	}
	seen := map[string]bool{}
	for _, server := range servers {
		if server == nil || !serverIDPattern.MatchString(server.GetId()) || utf16Length(server.GetId()) > 256 || seen[server.GetId()] {
			return invalid("environmentConfig.config.mcpServers has invalid or duplicate id")
		}
		seen[server.GetId()] = true
		switch transport := server.GetTransport().(type) {
		case *McpServer_Stdio:
			if transport.Stdio == nil || len(transport.Stdio.Command) == 0 || len(transport.Stdio.Command) > maxMCPCommandParts {
				return invalid("environmentConfig.config.mcpServers.stdio.command has invalid dimensions")
			}
			for _, command := range transport.Stdio.Command {
				if strings.TrimSpace(command) == "" || utf16Length(command) > maxMCPItem || hasMCPControl(command) {
					return invalid("environmentConfig.config.mcpServers.stdio.command contains an invalid item")
				}
			}
			if err := validateMCPSecrets(transport.Stdio.Env, "environmentConfig.config.mcpServers.stdio.env"); err != nil {
				return err
			}
		case *McpServer_Http:
			if transport.Http == nil || !validMCPURL(transport.Http.Url) {
				return invalid("environmentConfig.config.mcpServers.http.url has invalid syntax")
			}
			if err := validateMCPSecrets(transport.Http.Headers, "environmentConfig.config.mcpServers.http.headers"); err != nil {
				return err
			}
		default:
			return invalid("environmentConfig.config.mcpServers.transport is required")
		}
	}
	return nil
}

func validateMCPSecrets(values map[string]string, name string) error {
	if len(values) > maxMCPSecretEntries {
		return invalid(name + " exceeds its entry limit")
	}
	for key, value := range values {
		if strings.TrimSpace(key) == "" || utf16Length(key) > maxMCPSecretKey || hasMCPControl(key) || utf16Length(value) > maxMCPItem || hasMCPControl(value) {
			return invalid(name + " contains an invalid key or value")
		}
	}
	return nil
}

func validMCPURL(value string) bool {
	if value == "" || utf16Length(value) > maxMCPURL {
		return false
	}
	u, err := url.Parse(value)
	if err != nil || (strings.ToLower(u.Scheme) != "http" && strings.ToLower(u.Scheme) != "https") || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || u.RawFragment != "" || u.Opaque != "" {
		return false
	}
	if port := u.Port(); port != "" {
		parsed, err := strconv.Atoi(port)
		if err != nil || parsed < 1 || parsed > 65535 {
			return false
		}
	} else if strings.HasSuffix(u.Host, ":") {
		return false
	}
	return true
}

func hasMCPControl(value string) bool {
	return hasControl(value) || strings.ContainsAny(value, "\u2028\u2029")
}

func validateStudioURL(value string) error {
	u, err := url.Parse(value)
	if err != nil || (strings.ToLower(u.Scheme) != "http" && strings.ToLower(u.Scheme) != "https") || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return invalid("environmentConfig.config.studioUrl has invalid syntax")
	}
	return nil
}

func validateLSPServers(servers []*LspServer) error {
	seen := map[string]bool{}
	for _, s := range servers {
		if s == nil || !serverIDPattern.MatchString(s.Id) || seen[s.Id] {
			return invalid("environmentConfig.config.lsp.servers has invalid or duplicate id")
		}
		seen[s.Id] = true
		if err := validateLSPServer(s); err != nil {
			return err
		}
	}
	return nil
}

func validateLSPServer(s *LspServer) error {
	if err := validateStringList(s.Command, true, false, false); err != nil {
		return invalid("environmentConfig.config.lsp.server.command must be a nonempty array of strings")
	}
	if err := validateStringList(s.Extensions, true, true, false); err != nil {
		return invalid("environmentConfig.config.lsp.server.extensions must be valid file extensions")
	}
	if err := validateStringList(s.RootMarkers, false, false, true); err != nil {
		return invalid("environmentConfig.config.lsp.server.rootMarkers must be project-relative without traversal")
	}
	if err := validateStringList(s.FirstMatchMarkers, false, false, true); err != nil {
		return invalid("environmentConfig.config.lsp.server.firstMatchMarkers must be project-relative without traversal")
	}
	return nil
}

func validateStringList(values []string, required, extension, marker bool) error {
	if len(values) == 0 {
		if required {
			return invalid("empty list")
		}
		return nil
	}
	for _, value := range values {
		if strings.TrimSpace(value) == "" || hasControl(value) {
			return invalid("blank/control value")
		}
		if extension {
			normalized := strings.ToLower(strings.TrimSpace(value))
			if len(normalized) < 2 || !strings.HasPrefix(normalized, ".") || strings.ContainsAny(normalized, "/\\") {
				return invalid("invalid extension")
			}
		}
		if marker {
			normalized := strings.TrimSpace(strings.ReplaceAll(value, "\\", "/"))
			if strings.HasPrefix(normalized, "/") || strings.Contains(normalized, ":") {
				return invalid("invalid marker")
			}
			for _, part := range strings.Split(normalized, "/") {
				if part == "" || part == "." || part == ".." {
					return invalid("invalid marker")
				}
			}
		}
	}
	return nil
}

func validateEnvironmentConfig(c *EnvironmentConfig) error {
	if c.Version == nil {
		return invalid("environmentConfig.version is required")
	}
	if c.GetVersion() < 0 {
		return invalid("environmentConfig.version must be non-negative")
	}
	if c.Config == nil {
		return invalid("environmentConfig.config is required")
	}
	return validateDaemonConfig(c.Config)
}
