package protocol

import (
	"net/url"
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
)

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
