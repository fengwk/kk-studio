package skills

import (
	"bytes"
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/go-git/go-git/v5/plumbing"
	"github.com/go-git/go-git/v5/plumbing/format/pktline"
	"github.com/go-git/go-git/v5/plumbing/protocol/packp"
	"github.com/go-git/go-git/v5/plumbing/protocol/packp/capability"
	"github.com/go-git/go-git/v5/plumbing/transport"
	transportclient "github.com/go-git/go-git/v5/plumbing/transport/client"
	githttp "github.com/go-git/go-git/v5/plumbing/transport/http"
)

func TestGoGitHTTPClientAcceptsBudgetTransport(t *testing.T) {
	endpoint, err := transport.NewEndpoint("https://140.82.112.3/example/skills.git")
	requireNoError(t, err)
	session, err := githttp.NewClient(secureHTTPClient()).NewUploadPackSession(endpoint, nil)
	requireNoError(t, err)
	if err := session.Close(); err != nil {
		t.Fatal(err)
	}

	hash := plumbing.NewHash("1111111111111111111111111111111111111111")
	advertised := packp.NewAdvRefs()
	advertised.Prefix = [][]byte{[]byte("# service=git-upload-pack"), pktline.Flush}
	advertised.Head = &hash
	advertised.References["refs/heads/main"] = hash
	if err := advertised.Capabilities.Add(capability.SymRef, "HEAD:refs/heads/main"); err != nil {
		t.Fatal(err)
	}
	var payload bytes.Buffer
	if err := advertised.Encode(&payload); err != nil {
		t.Fatal(err)
	}
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/example/skills.git/info/refs" || r.URL.Query().Get("service") != "git-upload-pack" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/x-git-upload-pack-advertisement")
		_, _ = w.Write(payload.Bytes())
	}))
	server.StartTLS()
	defer server.Close()

	base := &http.Transport{
		Proxy: nil,
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return (&net.Dialer{Timeout: time.Second}).DialContext(ctx, network, server.Listener.Addr().String())
		},
		// The fixture server uses a self-signed test certificate.
		TLSClientConfig:    &tls.Config{InsecureSkipVerify: true},
		DisableCompression: true,
	}
	secure := &http.Client{Transport: &budgetTransport{base: base}, CheckRedirect: secureRedirect}
	original := transportclient.Protocols["https"]
	transportclient.InstallProtocol("https", githttp.NewClient(secure))
	t.Cleanup(func() { transportclient.InstallProtocol("https", original) })

	ctx, budget := withFetchBudget(context.Background())
	refs, err := listRemote(ctx, "https://140.82.112.3/example/skills.git")
	requireNoError(t, err)
	if _, ok := refs.branches["main"]; !ok {
		t.Fatalf("branches = %v, want main", refs.branches)
	}
	budget.mu.Lock()
	used := budget.used
	budget.mu.Unlock()
	if used == 0 {
		t.Fatal("budgetTransport did not count response bytes")
	}
}
