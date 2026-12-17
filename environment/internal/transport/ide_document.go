package transport

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
)

var ideStaticBase = regexp.MustCompile(`^/ide-static/[A-Za-z0-9][A-Za-z0-9._+-]*$`)

// IDEDocumentRequest carries Studio-generated metadata separately from browser headers.
type IDEDocumentRequest struct {
	ViewRequest
	StudioOrigin string
	StaticBase   string
}

type ideDocumentResolver interface {
	ResolveIDEDocument(context.Context, IDEDocumentRequest) (ViewUpstream, error)
}

// ValidateIDEHeaders accepts only managed document root GETs with an HTTP(S) origin and a
// single version segment. The opaque management credential is supplied by the local service.
func (r IDEDocumentRequest) ValidateIDEHeaders() error {
	path, _, _ := strings.Cut(r.Path, "?")
	u, err := url.Parse(r.StudioOrigin)
	if r.Mode != "http" || r.Method != http.MethodGet || path != "/" || strings.Contains(r.Path, "#") ||
		err != nil || hasUnsafeHeaderCharacter(r.StudioOrigin) || strings.ContainsAny(r.StudioOrigin, "?#") ||
		(u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" || u.User != nil || u.Path != "" ||
		strings.HasSuffix(u.Host, ":") || !ideStaticBase.MatchString(r.StaticBase) {
		return fmt.Errorf("invalid IDE document metadata")
	}
	if strings.ContainsAny(u.Host, "[]") || strings.Contains(u.Hostname(), ":") {
		if !strings.HasPrefix(u.Host, "[") || !strings.Contains(u.Hostname(), ":") || net.ParseIP(u.Hostname()) == nil {
			return fmt.Errorf("invalid IDE document origin host")
		}
	}
	if port := u.Port(); port != "" {
		if n, err := strconv.ParseUint(port, 10, 16); err != nil || n == 0 {
			return fmt.Errorf("invalid IDE document origin port")
		}
	}
	return nil
}

func isStudioIDEHeader(name string) bool {
	return strings.HasPrefix(strings.ToLower(name), "x-kk-studio-")
}
