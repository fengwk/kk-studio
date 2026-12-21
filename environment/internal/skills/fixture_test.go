package skills

import (
	"context"
	"encoding/json"
	"errors"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"

	git "github.com/go-git/go-git/v5"
	"github.com/go-git/go-git/v5/plumbing"
	"github.com/go-git/go-git/v5/plumbing/object"
	"github.com/go-git/go-git/v5/plumbing/protocol/packp"
	"github.com/go-git/go-git/v5/plumbing/protocol/packp/capability"
	"github.com/go-git/go-git/v5/plumbing/storer"
	"github.com/go-git/go-git/v5/plumbing/transport"
	"github.com/go-git/go-git/v5/plumbing/transport/client"
	"github.com/go-git/go-git/v5/plumbing/transport/server"
	"go.yaml.in/yaml/v3"
)

type testLoader map[string]storer.Storer

func (l testLoader) Load(ep *transport.Endpoint) (storer.Storer, error) {
	if s, ok := l[ep.String()]; ok {
		return s, nil
	}
	if s, ok := l[ep.Path]; ok {
		return s, nil
	}
	return nil, transport.ErrRepositoryNotFound
}

type noShallowTransport struct{ inner transport.Transport }

func (t noShallowTransport) NewUploadPackSession(ep *transport.Endpoint, auth transport.AuthMethod) (transport.UploadPackSession, error) {
	session, err := t.inner.NewUploadPackSession(ep, auth)
	if err != nil {
		return nil, err
	}
	return &noShallowSession{UploadPackSession: session}, nil
}

func (t noShallowTransport) NewReceivePackSession(ep *transport.Endpoint, auth transport.AuthMethod) (transport.ReceivePackSession, error) {
	return t.inner.NewReceivePackSession(ep, auth)
}

type noShallowSession struct{ transport.UploadPackSession }

func (s *noShallowSession) UploadPack(ctx context.Context, req *packp.UploadPackRequest) (*packp.UploadPackResponse, error) {
	clone := *req
	clone.Depth = packp.DepthCommits(0)
	clone.Shallows = nil
	if req.Capabilities != nil {
		caps := capability.NewList()
		for _, c := range req.Capabilities.All() {
			if c == capability.Shallow {
				continue
			}
			values := req.Capabilities.Get(c)
			if err := caps.Add(c, values...); err != nil {
				return nil, err
			}
		}
		clone.Capabilities = caps
	}
	return s.UploadPackSession.UploadPack(ctx, &clone)
}

// useTestRemote serves one canonical HTTPS repository from an in-memory go-git
// transport so tests stay offline and never invoke a host Git executable.
func useTestRemote(t *testing.T, canonical string, repo *git.Repository) {
	t.Helper()
	parsed, err := url.Parse(canonical)
	if err != nil {
		t.Fatal(err)
	}
	loader := testLoader{canonical: repo.Storer, parsed.Path: repo.Storer}
	originalProtocol := client.Protocols["https"]
	client.InstallProtocol("https", noShallowTransport{inner: server.NewClient(loader)})
	originalLookup := lookupHost
	lookupHost = func(context.Context, string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("140.82.112.3")}, nil
	}
	t.Cleanup(func() {
		client.InstallProtocol("https", originalProtocol)
		lookupHost = originalLookup
	})
}

func newFixtureRepo(t *testing.T, branch string) (*git.Repository, string) {
	t.Helper()
	dir := t.TempDir()
	repo, err := git.PlainInitWithOptions(dir, &git.PlainInitOptions{
		InitOptions: git.InitOptions{DefaultBranch: plumbing.NewBranchReferenceName(branch)},
	})
	if err != nil {
		t.Fatal(err)
	}
	return repo, dir
}

func fixtureSignature() *object.Signature {
	return &object.Signature{Name: "Test", Email: "test@example.com", When: time.Unix(1700000000, 0).UTC()}
}

func commitFixture(t *testing.T, repo *git.Repository, message string) plumbing.Hash {
	t.Helper()
	worktree, err := repo.Worktree()
	if err != nil {
		t.Fatal(err)
	}
	if err := worktree.AddWithOptions(&git.AddOptions{All: true}); err != nil {
		t.Fatal(err)
	}
	hash, err := worktree.Commit(message, &git.CommitOptions{Author: fixtureSignature(), Committer: fixtureSignature()})
	if err != nil {
		t.Fatal(err)
	}
	return hash
}

func yamlScalar(value string) string {
	data, err := yaml.Marshal(value)
	if err != nil {
		panic(err)
	}
	return strings.TrimSpace(string(data))
}

func writeFixtureFile(t *testing.T, root, rel, content string, mode os.FileMode) {
	t.Helper()
	path := filepath.Join(root, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), mode); err != nil {
		t.Fatal(err)
	}
}

func skillMarkdownForTest(name, description string) string {
	return "---\nname: " + yamlScalar(name) + "\ndescription: " + yamlScalar(description) + "\n---\n\n# " + name + "\n"
}

func writeFixtureSkill(t *testing.T, root, relDir, name, description string, files map[string]string) {
	t.Helper()
	skill := skillMarkdownForTest(name, description)
	writeFixtureFile(t, root, filepath.ToSlash(filepath.Join(relDir, "SKILL.md")), skill, 0o644)
	for rel, content := range files {
		writeFixtureFile(t, root, filepath.ToSlash(filepath.Join(relDir, rel)), content, 0o644)
	}
}

func executeJSON(t *testing.T, ctx context.Context, cardRoot string, request Request) (Result, error) {
	t.Helper()
	data, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	response, err := Execute(ctx, cardRoot, data)
	if err != nil {
		return Result{}, err
	}
	var result Result
	if err := json.Unmarshal(response, &result); err != nil {
		t.Fatalf("invalid result JSON: %v (%s)", err, response)
	}
	return result, nil
}

func requireItem(t *testing.T, result Result, name string) Item {
	t.Helper()
	for _, item := range result.Items {
		if item.Name == name {
			return item
		}
	}
	t.Fatalf("item %q not found in %#v", name, result.Items)
	return Item{}
}

func requireNoError(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func requireErrorCode(t *testing.T, err error, code string) {
	t.Helper()
	if err == nil || Code(err) != code {
		t.Fatalf("error = %v (code %q), want %s", err, Code(err), code)
	}
	var domain *Error
	if !errors.As(err, &domain) {
		t.Fatalf("error %v is not a domain error", err)
	}
}

// Cards are secured before any descendants are created, as in production.
func newTestCardRoot(t *testing.T) string {
	t.Helper()
	root := t.TempDir()
	requireNoError(t, native.EnsurePrivateDirectory(root))
	return root
}
