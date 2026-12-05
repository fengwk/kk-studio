package protocol

import (
	"net/url"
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
	if local := c.LocalAgent; local != nil && local.MaxConcurrentSessions != nil && (local.GetMaxConcurrentSessions() < 1 || local.GetMaxConcurrentSessions() > 128) {
		return invalid("environmentConfig.config.localAgent.maxConcurrentSessions must be in 1..128")
	}
	return nil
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
