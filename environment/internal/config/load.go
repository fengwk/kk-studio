package config

import (
	"errors"
	"net/url"
	"strconv"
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

func hasControl(s string) bool {
	for _, r := range s {
		if unicode.IsControl(r) || r == '\u2028' || r == '\u2029' {
			return true
		}
	}
	return false
}
