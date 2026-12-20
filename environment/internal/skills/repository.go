package skills

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"
)

// lookupHost is a variable so tests can verify outbound address policy without DNS.
var lookupHost = func(ctx context.Context, host string) ([]netip.Addr, error) {
	return net.DefaultResolver.LookupNetIP(ctx, "ip", host)
}

var specialPurposePrefixes = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("255.255.255.255/32"),
	netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("2001::/32"),
	netip.MustParsePrefix("64:ff9b::/96"),
}

func isPublicAddr(addr netip.Addr) bool {
	if !addr.IsValid() {
		return false
	}
	addr = addr.Unmap()
	if !addr.IsGlobalUnicast() || addr.IsPrivate() || addr.IsLoopback() ||
		addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() || addr.IsMulticast() || addr.IsUnspecified() {
		return false
	}
	for _, prefix := range specialPurposePrefixes {
		if prefix.Contains(addr) {
			return false
		}
	}
	return true
}

// validatePublicHost resolves a host and requires every address to be public.
func validatePublicHost(ctx context.Context, host string) error {
	if host == "" || strings.ContainsRune(host, '%') {
		return fail("REPOSITORY_INVALID", 400, "repository host is invalid")
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		if !isPublicAddr(addr) {
			return fail("REPOSITORY_INVALID", 400, "repository host must resolve to a public address")
		}
		return nil
	}
	addresses, err := lookupHost(ctx, host)
	if err != nil {
		if ctxErr := contextError(ctx); ctxErr != nil {
			return ctxErr
		}
		return fail("SOURCE_UNAVAILABLE", 503, "repository host could not be resolved")
	}
	if len(addresses) == 0 {
		return fail("SOURCE_UNAVAILABLE", 503, "repository host could not be resolved")
	}
	for _, addr := range addresses {
		if !isPublicAddr(addr) {
			return fail("REPOSITORY_INVALID", 400, "repository host must resolve only to public addresses")
		}
	}
	return nil
}

func validRepositorySegment(segment string) bool {
	if segment == "" || segment == "." || segment == ".." {
		return false
	}
	for i := 0; i < len(segment); i++ {
		c := segment[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' ||
			c == '.' || c == '_' || c == '~' || c == '-') {
			return false
		}
	}
	return true
}

// normalizeRepository accepts public HTTPS Git URLs and GitHub owner/repo[.git] shorthand.
func normalizeRepository(input string) (string, error) {
	if input == "" || !utf8.ValidString(input) || len(input) > 2048 {
		return "", fail("REPOSITORY_INVALID", 400, "repository must be a public HTTPS Git URL or GitHub owner/repo shorthand")
	}
	if strings.TrimSpace(input) != input {
		return "", fail("REPOSITORY_INVALID", 400, "repository must not contain surrounding whitespace")
	}
	for _, r := range input {
		if unicode.IsControl(r) || unicode.IsSpace(r) {
			return "", fail("REPOSITORY_INVALID", 400, "repository contains whitespace or control characters")
		}
	}
	if strings.Contains(input, "\\") {
		return "", fail("REPOSITORY_INVALID", 400, "repository path is invalid")
	}
	if !strings.Contains(input, "://") {
		parts := strings.Split(input, "/")
		if len(parts) != 2 || !validRepositorySegment(parts[0]) || !validRepositorySegment(parts[1]) {
			return "", fail("REPOSITORY_INVALID", 400, "repository shorthand must be GitHub owner/repo[.git]")
		}
		owner, repo := parts[0], strings.TrimSuffix(parts[1], ".git")
		if repo == "" || !validRepositorySegment(repo) {
			return "", fail("REPOSITORY_INVALID", 400, "repository shorthand must be GitHub owner/repo[.git]")
		}
		return "https://github.com/" + owner + "/" + repo + ".git", nil
	}
	parsed, err := url.Parse(input)
	if err != nil || parsed.Scheme != "https" || parsed.Opaque != "" || parsed.User != nil ||
		parsed.Host == "" || parsed.Hostname() == "" || parsed.RawQuery != "" || parsed.ForceQuery ||
		parsed.Fragment != "" || parsed.RawFragment != "" {
		return "", fail("REPOSITORY_INVALID", 400, "repository must be a public HTTPS Git URL without credentials, query or fragment")
	}
	host := strings.ToLower(parsed.Hostname())
	if strings.Contains(host, "%") || strings.Contains(parsed.Host, ":") && parsed.Port() == "" && !strings.HasSuffix(parsed.Host, "]") {
		return "", fail("REPOSITORY_INVALID", 400, "repository host is invalid")
	}
	port := parsed.Port()
	if port != "" {
		number, err := strconv.ParseUint(port, 10, 16)
		if err != nil || number == 0 {
			return "", fail("REPOSITORY_INVALID", 400, "repository port is invalid")
		}
	}
	path := parsed.EscapedPath()
	if strings.Contains(path, "%") || !strings.HasPrefix(path, "/") || path == "/" {
		return "", fail("REPOSITORY_INVALID", 400, "repository path is invalid")
	}
	path = strings.TrimSuffix(path, "/")
	if path == "" || path == "/" {
		return "", fail("REPOSITORY_INVALID", 400, "repository path is invalid")
	}
	segments := strings.Split(strings.TrimPrefix(path, "/"), "/")
	for _, segment := range segments {
		if !validRepositorySegment(segment) {
			return "", fail("REPOSITORY_INVALID", 400, "repository path is invalid")
		}
	}
	if host == "github.com" && len(segments) == 2 {
		repo := strings.TrimSuffix(segments[1], ".git")
		if repo == "" || !validRepositorySegment(repo) {
			return "", fail("REPOSITORY_INVALID", 400, "repository path is invalid")
		}
		path = "/" + segments[0] + "/" + repo + ".git"
	}
	hostPort := host
	if port != "" && port != "443" {
		hostPort = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		hostPort = "[" + host + "]"
	}
	return "https://" + hostPort + path, nil
}

func validateFullRef(ref string) error {
	if !strings.HasPrefix(ref, "refs/heads/") && !strings.HasPrefix(ref, "refs/tags/") {
		return errors.New("ref must be a branch or tag reference")
	}
	rest := ref[len("refs/"):]
	if !validRefName(rest) {
		return errors.New("ref name is invalid")
	}
	return nil
}

func validateShortRef(ref string) error {
	if validCommit(ref) {
		return errors.New("commit IDs are not refs")
	}
	if !validRefName(ref) {
		return errors.New("ref name is invalid")
	}
	return nil
}

func validRefName(ref string) bool {
	if ref == "" || len(ref) > 255 || !utf8.ValidString(ref) || strings.HasPrefix(ref, "/") || strings.HasSuffix(ref, "/") {
		return false
	}
	if strings.Contains(ref, "..") || strings.Contains(ref, "@{") || strings.Contains(ref, "//") {
		return false
	}
	if ref == "@" {
		return false
	}
	for _, r := range ref {
		if unicode.IsControl(r) || unicode.IsSpace(r) || strings.ContainsRune(`~^:?*[\`, r) {
			return false
		}
	}
	for _, component := range strings.Split(ref, "/") {
		if component == "" || component == "." || component == ".." ||
			strings.HasPrefix(component, ".") || strings.HasSuffix(component, ".") ||
			strings.HasSuffix(component, ".lock") {
			return false
		}
	}
	return true
}

func validateRefSyntax(ref string) (string, error) {
	if strings.HasPrefix(ref, "refs/") {
		if err := validateFullRef(ref); err != nil {
			return "", fail("REF_INVALID", 400, "ref is invalid")
		}
		return ref, nil
	}
	if err := validateShortRef(ref); err != nil {
		return "", fail("REF_INVALID", 400, "ref is invalid")
	}
	return ref, nil
}

func refKind(ref string) (kind string, short string, ok bool) {
	switch {
	case strings.HasPrefix(ref, "refs/heads/"):
		return "branch", strings.TrimPrefix(ref, "refs/heads/"), true
	case strings.HasPrefix(ref, "refs/tags/"):
		return "tag", strings.TrimPrefix(ref, "refs/tags/"), true
	default:
		return "", "", false
	}
}
