package config

import (
	"errors"
	"net/url"
	"path/filepath"
	"strconv"
	"strings"
	"unicode"
)

func parseProxy(p *string) (*string, error) {
	if p == nil {
		return nil, nil
	}
	u, err := url.Parse(*p)
	if err != nil || u.Scheme != "http" || u.Hostname() == "" || u.Hostname() == "*" || u.Port() == "" || u.User != nil || u.Path != "" || u.RawQuery != "" || u.Fragment != "" {
		return nil, errors.New("invalid")
	}
	port, err := strconv.Atoi(u.Port())
	if err != nil || port < 1 || port > 65535 {
		return nil, errors.New("invalid")
	}
	v := "http://" + u.Host
	return &v, nil
}

func validStringList(values []string, required bool) bool {
	if required && len(values) == 0 {
		return false
	}
	for _, value := range values {
		if strings.TrimSpace(value) == "" || hasControl(value) {
			return false
		}
	}
	return true
}

func normalizeExtensions(values []string) []string {
	normalized := make([]string, len(values))
	for i, value := range values {
		normalized[i] = strings.ToLower(strings.TrimSpace(value))
	}
	return normalized
}

func normalizeMarkers(values []string) []string {
	normalized := make([]string, len(values))
	for i, value := range values {
		normalized[i] = strings.ReplaceAll(strings.TrimSpace(value), `\`, "/")
	}
	return normalized
}

func validRelativePath(s string) bool {
	if s == "" || filepath.IsAbs(s) || strings.ContainsAny(s, `\\:`) || hasControl(s) {
		return false
	}
	for _, part := range strings.Split(s, "/") {
		if part == "" || part == "." || part == ".." {
			return false
		}
	}
	return true
}

func hasControl(s string) bool {
	for _, r := range s {
		if unicode.IsControl(r) || r == '\u2028' || r == '\u2029' {
			return true
		}
	}
	return false
}
