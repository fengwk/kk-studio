package skills

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"testing"

	transportclient "github.com/go-git/go-git/v5/plumbing/transport/client"
	githttp "github.com/go-git/go-git/v5/plumbing/transport/http"
)

// The in-memory Git server does not implement shallow fetch. Use Git only as
// an isolated test server; the production client must negotiate depth one.
func TestShallowHTTPSDiscoveryAndCommitPin(t *testing.T) {
	repo, dir := newFixtureRepo(t, "main")
	writeFixtureSkill(t, dir, "notes", "Notes", "Initial", nil)
	commitFixture(t, repo, "first")
	writeFixtureSkill(t, dir, "notes", "Notes", "Review notes", nil)
	tip := commitFixture(t, repo, "second")
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		args := []string{"upload-pack", "--stateless-rpc"}
		switch r.URL.Path {
		case "/example/skills.git/info/refs":
			args = append(args, "--advertise-refs")
			w.Header().Set("Content-Type", "application/x-git-upload-pack-advertisement")
			_, _ = io.WriteString(w, "001e# service=git-upload-pack\n0000")
		case "/example/skills.git/git-upload-pack":
			w.Header().Set("Content-Type", "application/x-git-upload-pack-result")
		default:
			http.NotFound(w, r)
			return
		}
		cmd := exec.CommandContext(r.Context(), "git", append(args, ".")...)
		cmd.Dir = dir
		cmd.Stdout = w
		if r.Method == http.MethodPost {
			body, err := io.ReadAll(r.Body)
			if err != nil || !bytes.Contains(body, []byte("deepen 1")) {
				t.Errorf("expected shallow request: %v", err)
				return
			}
			cmd.Stdin = bytes.NewReader(body)
		}
		if err := cmd.Run(); err != nil {
			t.Errorf("fixture upload-pack: %v", err)
		}
	}))
	defer server.Close()
	base := server.Client().Transport.(*http.Transport).Clone()
	base.TLSClientConfig.ServerName = "example.com"
	base.DialContext = func(ctx context.Context, network, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, network, server.Listener.Addr().String())
	}
	client := &http.Client{Transport: &budgetTransport{base: base}, CheckRedirect: secureRedirect}
	original := transportclient.Protocols["https"]
	transportclient.InstallProtocol("https", githttp.NewClient(client))
	t.Cleanup(func() { transportclient.InstallProtocol("https", original) })

	card := newTestCardRoot(t)
	const url = "https://140.82.112.3/example/skills.git"
	preview, err := executeJSON(t, t.Context(), card, Request{Action: "discover", Repository: url})
	requireNoError(t, err)
	item := requireItem(t, preview, "Notes")
	if item.Commit != tip.String() || item.Description != "Review notes" {
		t.Fatalf("unexpected preview: %+v", item)
	}
	writeFixtureSkill(t, dir, "notes", "Notes", "Changed", nil)
	commitFixture(t, repo, "third")
	_, err = executeJSON(t, t.Context(), card, Request{Action: "add", Repository: url, Names: []string{item.Name}, Ref: item.Ref, Commit: item.Commit})
	requireErrorCode(t, err, "SOURCE_CHANGED")
}
