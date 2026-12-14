package protocol

import (
	"net/url"
	"regexp"
	"strconv"
	"strings"
)

func validateEnvironmentConfig(c *EnvironmentConfig) error {
	if c.Version == nil || c.GetVersion() < 0 {
		return invalid("environmentConfig.version must be present and non-negative")
	}
	if c.Config == nil {
		return invalid("environmentConfig.config is required")
	}
	if c.Config.BashExecutable != nil && (strings.TrimSpace(c.Config.GetBashExecutable()) == "" || hasControl(c.Config.GetBashExecutable())) {
		return invalid("environmentConfig.config.bashExecutable is invalid")
	}
	if c.Config.ProxyUrl != nil && !validProxyURL(c.Config.GetProxyUrl()) {
		return invalid("environmentConfig.config.proxyUrl has invalid syntax")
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
	maxMCPTools         = 128
	maxMCPToolName      = 256
	maxLSPEnvEntries    = 64
	maxLSPEnvKey        = 256
	maxLSPEnvValue      = 4096
)

var lspEnvKeyPattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)

// ValidateMCPServers validates MCP configuration independently of the removed environment snapshot.
func ValidateMCPServers(servers []*McpServer) error {
	if len(servers) > maxMCPServers {
		return invalid("mcp.servers exceeds its limit")
	}
	seen := map[string]bool{}
	for _, server := range servers {
		if server == nil || !serverIDPattern.MatchString(server.GetId()) || utf16Length(server.GetId()) > 256 || seen[server.GetId()] {
			return invalid("mcp.servers has invalid or duplicate id")
		}
		seen[server.GetId()] = true
		if server.TimeoutSeconds > 3600 {
			return invalid("mcp.server.timeoutSeconds must be zero or between 1 and 3600")
		}
		if err := validateMCPToolLists(server.IncludeTools, server.ExcludeTools); err != nil {
			return err
		}
		switch transport := server.GetTransport().(type) {
		case *McpServer_Stdio:
			if transport.Stdio == nil || len(transport.Stdio.Command) == 0 || len(transport.Stdio.Command) > maxMCPCommandParts {
				return invalid("mcp.servers.stdio.command has invalid dimensions")
			}
			for _, command := range transport.Stdio.Command {
				if strings.TrimSpace(command) == "" || utf16Length(command) > maxMCPItem || hasMCPControl(command) {
					return invalid("mcp.servers.stdio.command contains an invalid item")
				}
			}
			if err := validateMCPSecrets(transport.Stdio.Env, "mcp.servers.stdio.env"); err != nil {
				return err
			}
			if !validMCPWorkingDirectory(transport.Stdio.Cwd) {
				return invalid("mcp.servers.stdio.cwd is invalid")
			}
		case *McpServer_Http:
			if transport.Http == nil || !validMCPURL(transport.Http.Url) {
				return invalid("mcp.servers.http.url has invalid syntax")
			}
			if err := validateMCPSecrets(transport.Http.Headers, "mcp.servers.http.headers"); err != nil {
				return err
			}
		default:
			return invalid("mcp.servers.transport is required")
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

func validateMCPToolLists(lists ...[]string) error {
	for _, values := range lists {
		if len(values) > maxMCPTools {
			return invalid("mcp server tool list exceeds its entry limit")
		}
		seen := make(map[string]struct{}, len(values))
		for _, value := range values {
			if strings.TrimSpace(value) == "" || utf16Length(value) > maxMCPToolName || hasMCPControl(value) {
				return invalid("mcp server tool list contains an invalid item")
			}
			if _, ok := seen[value]; ok {
				return invalid("mcp server tool list contains a duplicate item")
			}
			seen[value] = struct{}{}
		}
	}
	return nil
}

func validMCPWorkingDirectory(value string) bool {
	if value == "" {
		return true
	}
	if utf16Length(value) > 4096 || hasMCPControl(value) {
		return false
	}
	if value == "~" || strings.HasPrefix(value, "~/") {
		return true
	}
	// Validate path syntax independent of the daemon host OS: accept POSIX roots,
	// drive-letter roots, and UNC roots in either slash form.
	if strings.HasPrefix(value, "/") || strings.HasPrefix(value, `\\`) {
		return true
	}
	return len(value) >= 3 && ((value[0] >= 'A' && value[0] <= 'Z') || (value[0] >= 'a' && value[0] <= 'z')) &&
		value[1] == ':' && (value[2] == '/' || value[2] == '\\')
}

func validateLSPEnv(values map[string]string) error {
	if len(values) > maxLSPEnvEntries {
		return invalid("lsp.server.env exceeds its entry limit")
	}
	for key, value := range values {
		if !lspEnvKeyPattern.MatchString(key) || utf16Length(key) > maxLSPEnvKey || utf16Length(value) > maxLSPEnvValue || hasMCPControl(value) {
			return invalid("lsp.server.env contains an invalid key or value")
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

// ValidateLSPServers validates LSP configuration independently of the removed environment snapshot.
func ValidateLSPServers(servers []*LspServer) error {
	seen := map[string]bool{}
	for _, s := range servers {
		if s == nil || !serverIDPattern.MatchString(s.Id) || seen[s.Id] {
			return invalid("lsp.servers has invalid or duplicate id")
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
		return invalid("lsp.server.command must be a nonempty array of strings")
	}
	if err := validateStringList(s.Extensions, true, true, false); err != nil {
		return invalid("lsp.server.extensions must be valid file extensions")
	}
	if err := validateStringList(s.RootMarkers, false, false, true); err != nil {
		return invalid("lsp.server.rootMarkers must be project-relative without traversal")
	}
	if err := validateStringList(s.FirstMatchMarkers, false, false, true); err != nil {
		return invalid("lsp.server.firstMatchMarkers must be project-relative without traversal")
	}
	if err := validateLSPEnv(s.Env); err != nil {
		return err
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
