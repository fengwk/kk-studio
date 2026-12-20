package skills

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	git "github.com/go-git/go-git/v5"
	"github.com/go-git/go-git/v5/config"
	"github.com/go-git/go-git/v5/plumbing"
	"github.com/go-git/go-git/v5/plumbing/filemode"
	"github.com/go-git/go-git/v5/plumbing/object"
	"github.com/go-git/go-git/v5/plumbing/transport"
	"github.com/go-git/go-git/v5/plumbing/transport/client"
	githttp "github.com/go-git/go-git/v5/plumbing/transport/http"
	"github.com/go-git/go-git/v5/storage/memory"
)

var errDownloadLimit = errors.New("source download exceeds limit")

type budgetKey struct{}

type fetchBudget struct {
	mu       sync.Mutex
	used     int64
	exceeded bool
}

func withFetchBudget(ctx context.Context) (context.Context, *fetchBudget) {
	budget := &fetchBudget{}
	return context.WithValue(ctx, budgetKey{}, budget), budget
}

func (b *fetchBudget) add(n int64) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.used += n
	if b.used > maxSourceDownload {
		b.exceeded = true
	}
	return b.exceeded
}

func (b *fetchBudget) over() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.exceeded
}

type budgetTransport struct {
	base http.RoundTripper
}

func (t *budgetTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	if req.URL == nil || req.URL.Scheme != "https" || req.URL.User != nil || req.URL.Hostname() == "" {
		return nil, errors.New("unsafe repository URL")
	}
	if err := validatePublicHost(req.Context(), req.URL.Hostname()); err != nil {
		return nil, err
	}
	response, err := t.base.RoundTrip(req)
	if err != nil {
		return nil, err
	}
	budget, _ := req.Context().Value(budgetKey{}).(*fetchBudget)
	if budget == nil {
		budget = &fetchBudget{}
	}
	response.Body = &budgetReadCloser{body: response.Body, budget: budget}
	return response, nil
}

type budgetReadCloser struct {
	body   io.ReadCloser
	budget *fetchBudget
	closed bool
}

func (r *budgetReadCloser) Read(p []byte) (int, error) {
	n, err := r.body.Read(p)
	if n > 0 && r.budget.add(int64(n)) {
		_ = r.body.Close()
		r.closed = true
		return 0, errDownloadLimit
	}
	return n, err
}

func (r *budgetReadCloser) Close() error {
	if r.closed {
		return nil
	}
	r.closed = true
	return r.body.Close()
}

func init() {
	client.InstallProtocol("https", githttp.NewClient(secureHTTPClient()))
}

func secureHTTPClient() *http.Client {
	base := &http.Transport{
		Proxy:                  nil,
		DialContext:            secureDialContext,
		TLSClientConfig:        &tls.Config{MinVersion: tls.VersionTLS12},
		MaxResponseHeaderBytes: 64 << 10,
		DisableCompression:     true,
		ForceAttemptHTTP2:      false,
		TLSHandshakeTimeout:    10 * time.Second,
		ResponseHeaderTimeout:  20 * time.Second,
		IdleConnTimeout:        30 * time.Second,
	}
	return &http.Client{
		Transport:     &budgetTransport{base: base},
		CheckRedirect: secureRedirect,
	}
}

func secureRedirect(req *http.Request, via []*http.Request) error {
	if len(via) >= maxHTTPRedirects {
		return errors.New("too many redirects")
	}
	if req.URL == nil || req.URL.Scheme != "https" || req.URL.User != nil || req.URL.Hostname() == "" {
		return errors.New("unsafe repository redirect")
	}
	return validatePublicHost(req.Context(), req.URL.Hostname())
}

func secureDialContext(ctx context.Context, network, address string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(address)
	if err != nil || host == "" || port == "" {
		return nil, errors.New("invalid repository dial address")
	}
	var addresses []netip.Addr
	if addr, err := netip.ParseAddr(host); err == nil {
		addresses = []netip.Addr{addr}
	} else {
		addresses, err = lookupHost(ctx, host)
		if err != nil {
			return nil, err
		}
	}
	if len(addresses) == 0 {
		return nil, errors.New("repository host resolved to no addresses")
	}
	for _, addr := range addresses {
		if !isPublicAddr(addr) {
			return nil, errors.New("repository host resolved to a non-public address")
		}
	}
	dialer := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
	var lastErr error
	for _, addr := range addresses {
		conn, err := dialer.DialContext(ctx, network, net.JoinHostPort(addr.Unmap().String(), port))
		if err == nil {
			return conn, nil
		}
		lastErr = err
		if ctx.Err() != nil {
			break
		}
	}
	if lastErr == nil {
		lastErr = errors.New("could not connect to repository host")
	}
	return nil, lastErr
}

func mapSourceError(ctx context.Context, err error, budget *fetchBudget) error {
	if err == nil {
		return nil
	}
	var domain *Error
	if errors.As(err, &domain) {
		return domain
	}
	if budget != nil && budget.over() {
		return fail("LIMIT_EXCEEDED", 413, "source download exceeds %d bytes", maxSourceDownload)
	}
	if ctxErr := contextError(ctx); ctxErr != nil {
		return ctxErr
	}
	switch {
	case errors.Is(err, transport.ErrRepositoryNotFound), errors.Is(err, transport.ErrAuthenticationRequired):
		return fail("SOURCE_UNAVAILABLE", 503, "repository is unavailable without credentials")
	case errors.Is(err, transport.ErrEmptyRemoteRepository):
		return fail("SOURCE_EMPTY", 422, "repository is empty")
	case errors.Is(err, plumbing.ErrReferenceNotFound):
		return fail("REF_NOT_FOUND", 404, "ref was not found in the repository")
	}
	message := strings.ToLower(err.Error())
	if strings.Contains(message, "shallow") || strings.Contains(message, "unsupported capability") {
		return fail("UNSUPPORTED_SOURCE", 422, "remote does not support the required shallow fetch")
	}
	if strings.Contains(message, "couldn't find remote ref") || strings.Contains(message, "reference not found") ||
		strings.Contains(message, "no matching refspec") {
		return fail("REF_NOT_FOUND", 404, "ref was not found in the repository")
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return fail("SOURCE_TIMEOUT", 504, "the source operation timed out")
	}
	if errors.Is(err, context.Canceled) {
		return fail("CANCELED", 503, "the source operation was cancelled")
	}
	return fail("SOURCE_UNAVAILABLE", 503, "could not fetch repository")
}

type remoteRefSet struct {
	branches   map[string]struct{}
	tags       map[string]struct{}
	headTarget string
	headHash   plumbing.Hash
}

func listRemote(ctx context.Context, repository string) (*remoteRefSet, error) {
	remote := git.NewRemote(memory.NewStorage(), &config.RemoteConfig{Name: "origin", URLs: []string{repository}})
	refs, err := remote.ListContext(ctx, &git.ListOptions{PeelingOption: git.AppendPeeled})
	if err != nil {
		return nil, err
	}
	if len(refs) > maxRemoteRefCount {
		return nil, fail("LIMIT_EXCEEDED", 413, "remote advertises too many references")
	}
	result := &remoteRefSet{branches: map[string]struct{}{}, tags: map[string]struct{}{}}
	for _, ref := range refs {
		name := ref.Name().String()
		if ref.Type() == plumbing.SymbolicReference {
			if name == plumbing.HEAD.String() {
				target := ref.Target().String()
				if strings.HasPrefix(target, "refs/heads/") {
					result.headTarget = target
				}
			}
			continue
		}
		if ref.Type() != plumbing.HashReference {
			continue
		}
		switch {
		case name == plumbing.HEAD.String():
			result.headHash = ref.Hash()
		case strings.HasPrefix(name, "refs/heads/"):
			result.branches[strings.TrimPrefix(name, "refs/heads/")] = struct{}{}
		case strings.HasPrefix(name, "refs/tags/"):
			short := strings.TrimPrefix(name, "refs/tags/")
			if strings.HasSuffix(short, "^{}") {
				continue
			}
			result.tags[short] = struct{}{}
		}
	}
	if result.headTarget != "" {
		if _, ok := result.branches[strings.TrimPrefix(result.headTarget, "refs/heads/")]; !ok {
			result.headTarget = ""
		}
	}
	return result, nil
}

func resolveRemoteRef(input string, refs *remoteRefSet) (string, error) {
	if input == "" {
		if refs.headTarget != "" {
			return refs.headTarget, nil
		}
		return "", fail("REF_NOT_FOUND", 404, "remote default branch is unavailable")
	}
	if strings.HasPrefix(input, "refs/heads/") || strings.HasPrefix(input, "refs/tags/") {
		if err := validateFullRef(input); err != nil {
			return "", fail("REF_INVALID", 400, "ref is invalid")
		}
		return input, nil
	}
	if err := validateShortRef(input); err != nil {
		return "", fail("REF_INVALID", 400, "ref is invalid")
	}
	_, isBranch := refs.branches[input]
	_, isTag := refs.tags[input]
	switch {
	case isBranch && isTag:
		return "", fail("REF_INVALID", 400, "ref is ambiguous between a branch and a tag")
	case isBranch:
		return "refs/heads/" + input, nil
	case isTag:
		return "refs/tags/" + input, nil
	default:
		return "", fail("REF_NOT_FOUND", 404, "ref was not found in the repository")
	}
}

type sourceRepo struct {
	repository string
	ref        string
	commit     string
	repo       *git.Repository
	tree       *object.Tree
	candidates []*candidate
}

type candidate struct {
	name        string
	description string
	path        string
	tree        *object.Tree
	size        int64
	files       int
}

func fetchSource(ctx context.Context, repository, refInput, expectedCommit, workDir string) (*sourceRepo, error) {
	canonical, err := normalizeRepository(repository)
	if err != nil {
		return nil, err
	}
	if err := validatePublicHost(ctx, hostFromURL(canonical)); err != nil {
		return nil, err
	}
	ctx, budget := withFetchBudget(ctx)
	canonicalRef := ""
	if refInput != "" && (strings.HasPrefix(refInput, "refs/heads/") || strings.HasPrefix(refInput, "refs/tags/")) {
		if err := validateFullRef(refInput); err != nil {
			return nil, fail("REF_INVALID", 400, "ref is invalid")
		}
		canonicalRef = refInput
	}
	if canonicalRef == "" {
		refs, err := listRemote(ctx, canonical)
		if err != nil {
			return nil, mapSourceError(ctx, err, budget)
		}
		canonicalRef, err = resolveRemoteRef(refInput, refs)
		if err != nil {
			return nil, err
		}
	}
	kind, _, ok := refKind(canonicalRef)
	if !ok {
		return nil, fail("REF_INVALID", 400, "ref is invalid")
	}
	repo, err := git.PlainInit(workDir, true)
	if err != nil {
		return nil, internalError("could not create staging repository", err)
	}
	refspec := config.RefSpec("+" + canonicalRef + ":" + canonicalRef)
	if _, err := repo.CreateRemote(&config.RemoteConfig{
		Name:  "origin",
		URLs:  []string{canonical},
		Fetch: []config.RefSpec{refspec},
	}); err != nil {
		return nil, internalError("could not configure staging repository", err)
	}
	fetchErr := repo.FetchContext(ctx, &git.FetchOptions{
		RemoteName: "origin",
		RefSpecs:   []config.RefSpec{refspec},
		Depth:      1,
		Tags:       git.NoTags,
		Force:      true,
	})
	if fetchErr != nil && !errors.Is(fetchErr, git.NoErrAlreadyUpToDate) {
		return nil, mapSourceError(ctx, fetchErr, budget)
	}
	reference, err := repo.Reference(plumbing.ReferenceName(canonicalRef), true)
	if err != nil {
		return nil, mapSourceError(ctx, err, budget)
	}
	commitHash := reference.Hash()
	if kind == "tag" {
		peeled, err := peelToCommit(repo, commitHash)
		if err != nil {
			return nil, fail("SOURCE_CHANGED", 409, "tag does not resolve to a commit")
		}
		commitHash = peeled
	}
	commitID := commitHash.String()
	if expectedCommit != "" && commitID != expectedCommit {
		return nil, fail("SOURCE_CHANGED", 409, "source ref moved or the confirmed commit is no longer current")
	}
	commit, err := repo.CommitObject(commitHash)
	if err != nil {
		return nil, fail("SOURCE_CHANGED", 409, "confirmed commit is unavailable")
	}
	tree, err := commit.Tree()
	if err != nil {
		return nil, fail("SOURCE_CHANGED", 409, "confirmed commit tree is unavailable")
	}
	source := &sourceRepo{
		repository: canonical,
		ref:        canonicalRef,
		commit:     commitID,
		repo:       repo,
		tree:       tree,
	}
	if err := scanSourceTree(ctx, source); err != nil {
		return nil, err
	}
	return source, nil
}

func hostFromURL(raw string) string {
	// normalizeRepository already validated the URL.
	parsed, err := parseHTTPSHost(raw)
	if err != nil {
		return ""
	}
	return parsed
}

func parseHTTPSHost(raw string) (string, error) {
	const prefix = "https://"
	if !strings.HasPrefix(raw, prefix) {
		return "", errors.New("not an HTTPS URL")
	}
	rest := raw[len(prefix):]
	if index := strings.IndexByte(rest, '/'); index >= 0 {
		rest = rest[:index]
	}
	if strings.HasPrefix(rest, "[") {
		end := strings.IndexByte(rest, ']')
		if end < 0 {
			return "", errors.New("invalid host")
		}
		return rest[1:end], nil
	}
	if index := strings.LastIndexByte(rest, ':'); index >= 0 {
		rest = rest[:index]
	}
	if rest == "" {
		return "", errors.New("empty host")
	}
	return strings.ToLower(rest), nil
}

func peelToCommit(repo *git.Repository, hash plumbing.Hash) (plumbing.Hash, error) {
	current := hash
	for depth := 0; depth < maxTagPeelDepth; depth++ {
		if _, err := repo.CommitObject(current); err == nil {
			return current, nil
		}
		tag, err := repo.TagObject(current)
		if err != nil {
			return plumbing.ZeroHash, err
		}
		if tag.TargetType != plumbing.TagObject && tag.TargetType != plumbing.CommitObject {
			return plumbing.ZeroHash, errors.New("tag target is not a commit")
		}
		current = tag.Target
	}
	return plumbing.ZeroHash, errors.New("tag nesting is too deep")
}

func scanSourceTree(ctx context.Context, source *sourceRepo) error {
	totalFiles := 0
	var totalBytes int64
	names := make(map[string]string)
	var walk func(tree *object.Tree, path string, depth int, inside *candidate) error
	walk = func(tree *object.Tree, path string, depth int, inside *candidate) error {
		if err := ctx.Err(); err != nil {
			return contextError(ctx)
		}
		entries := append([]object.TreeEntry(nil), tree.Entries...)
		slices.SortFunc(entries, func(a, b object.TreeEntry) int { return strings.Compare(a.Name, b.Name) })
		seen := make(map[string]string, len(entries))
		var dirs []object.TreeEntry
		var skillMD *object.TreeEntry
		var localSize int64
		localFiles := 0
		for index := range entries {
			entry := entries[index]
			if err := validateComponent(entry.Name); err != nil {
				return fail("UNSAFE_ENTRY", 422, "source contains an unsafe path entry")
			}
			folded := strings.ToLower(entry.Name)
			if previous, duplicate := seen[folded]; duplicate && previous != entry.Name {
				return fail("UNSAFE_ENTRY", 422, "source contains a case-insensitive path collision")
			}
			seen[folded] = entry.Name
			switch entry.Mode {
			case filemode.Dir:
				dirs = append(dirs, entry)
			case filemode.Regular, filemode.Executable:
				size, err := source.repo.Storer.EncodedObjectSize(entry.Hash)
				if err != nil || size < 0 {
					return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
				}
				if size > maxSourceUnpacked {
					return fail("LIMIT_EXCEEDED", 413, "source exceeds the unpacked size limit")
				}
				totalFiles++
				if totalFiles > maxSourceFiles {
					return fail("LIMIT_EXCEEDED", 413, "source exceeds %d files", maxSourceFiles)
				}
				totalBytes += size
				if totalBytes > maxSourceUnpacked {
					return fail("LIMIT_EXCEEDED", 413, "source exceeds %d bytes unpacked", maxSourceUnpacked)
				}
				localFiles++
				localSize += size
				if inside == nil && entry.Name == "SKILL.md" {
					copy := entry
					skillMD = &copy
				}
			default:
				return fail("UNSAFE_ENTRY", 422, "source contains a symbolic link, submodule or special entry")
			}
		}
		if inside != nil {
			inside.size += localSize
			inside.files += localFiles
			if inside.size > maxSkillBytes {
				return fail("LIMIT_EXCEEDED", 413, "skill exceeds %d bytes", maxSkillBytes)
			}
		}
		if inside == nil && skillMD != nil {
			if len(source.candidates) >= maxSkills {
				return fail("LIMIT_EXCEEDED", 413, "source contains more than %d skills", maxSkills)
			}
			blob, err := object.GetBlob(source.repo.Storer, skillMD.Hash)
			if err != nil {
				return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
			}
			if blob.Size > maxSkillMDBytes {
				return fail("LIMIT_EXCEEDED", 413, "SKILL.md exceeds %d bytes", maxSkillMDBytes)
			}
			reader, err := blob.Reader()
			if err != nil {
				return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
			}
			data, readErr := io.ReadAll(io.LimitReader(reader, maxSkillMDBytes+1))
			closeErr := reader.Close()
			if readErr != nil || closeErr != nil {
				return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
			}
			if len(data) > maxSkillMDBytes {
				return fail("LIMIT_EXCEEDED", 413, "SKILL.md exceeds %d bytes", maxSkillMDBytes)
			}
			name, description, err := parseSkillMetadata(data)
			if err != nil {
				return fail("INVALID_SKILL", 422, "skill at %s is invalid: %v", displaySourcePath(path), err)
			}
			if err := validateSourcePath(path); err != nil {
				return fail("UNSAFE_ENTRY", 422, "source contains an unsafe skill path")
			}
			if previous, duplicate := names[name]; duplicate {
				return fail("DUPLICATE_SKILL_NAME", 409, "source contains duplicate skill name %q at %s and %s", name, displaySourcePath(previous), displaySourcePath(path))
			}
			names[name] = path
			current := &candidate{name: name, description: description, path: path, tree: tree, size: localSize, files: localFiles}
			if current.size > maxSkillBytes {
				return fail("LIMIT_EXCEEDED", 413, "skill exceeds %d bytes", maxSkillBytes)
			}
			source.candidates = append(source.candidates, current)
			inside = current
		}
		if depth+1 > maxSourceDepth && len(dirs) > 0 {
			return fail("LIMIT_EXCEEDED", 413, "source exceeds directory depth %d", maxSourceDepth)
		}
		for _, dir := range dirs {
			childPath := dir.Name
			if path != "." {
				childPath = path + "/" + dir.Name
			}
			child, err := object.GetTree(source.repo.Storer, dir.Hash)
			if err != nil {
				return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
			}
			if err := walk(child, childPath, depth+1, inside); err != nil {
				return err
			}
		}
		return nil
	}
	if err := walk(source.tree, ".", 0, nil); err != nil {
		return err
	}
	slices.SortFunc(source.candidates, func(a, b *candidate) int { return strings.Compare(a.path, b.path) })
	return nil
}

func displaySourcePath(path string) string {
	if path == "" || path == "." {
		return "."
	}
	return path
}

type extractFile struct {
	rel  string
	mode filemode.FileMode
	hash plumbing.Hash
	size int64
}

// extractCandidate writes one candidate skill into stageRel below the card root.
func extractCandidate(card *cardRoot, source *sourceRepo, target *candidate, stageRel string) (string, error) {
	if err := ensureRealDir(card.root, filepath.Dir(localPath(stageRel)), 0o700); err != nil {
		return "", err
	}
	if err := card.root.Mkdir(localPath(stageRel), 0o700); err != nil {
		return "", internalError("could not create skill staging directory", err)
	}
	var files []extractFile
	var dirs []string
	lowerPaths := map[string]string{}
	var collect func(tree *object.Tree, rel string, depth int) error
	collect = func(tree *object.Tree, rel string, depth int) error {
		entries := append([]object.TreeEntry(nil), tree.Entries...)
		slices.SortFunc(entries, func(a, b object.TreeEntry) int { return strings.Compare(a.Name, b.Name) })
		seen := map[string]string{}
		for _, entry := range entries {
			if err := validateComponent(entry.Name); err != nil {
				return fail("UNSAFE_ENTRY", 422, "source contains an unsafe path entry")
			}
			foldedName := strings.ToLower(entry.Name)
			if previous, duplicate := seen[foldedName]; duplicate && previous != entry.Name {
				return fail("UNSAFE_ENTRY", 422, "source contains a case-insensitive path collision")
			}
			seen[foldedName] = entry.Name
			childRel := entry.Name
			if rel != "" {
				childRel = rel + "/" + entry.Name
			}
			if len(childRel) > maxPathBytes {
				return fail("UNSAFE_ENTRY", 422, "source path is too long")
			}
			foldedPath := strings.ToLower(childRel)
			if previous, duplicate := lowerPaths[foldedPath]; duplicate && previous != childRel {
				return fail("UNSAFE_ENTRY", 422, "source contains a case-insensitive path collision")
			}
			lowerPaths[foldedPath] = childRel
			switch entry.Mode {
			case filemode.Dir:
				if depth+1 > maxSourceDepth {
					return fail("LIMIT_EXCEEDED", 413, "source exceeds directory depth %d", maxSourceDepth)
				}
				dirs = append(dirs, childRel)
				child, err := object.GetTree(source.repo.Storer, entry.Hash)
				if err != nil {
					return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
				}
				if err := collect(child, childRel, depth+1); err != nil {
					return err
				}
			case filemode.Regular, filemode.Executable:
				size, err := source.repo.Storer.EncodedObjectSize(entry.Hash)
				if err != nil || size < 0 {
					return fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
				}
				files = append(files, extractFile{rel: childRel, mode: entry.Mode, hash: entry.Hash, size: size})
			default:
				return fail("UNSAFE_ENTRY", 422, "source contains a symbolic link, submodule or special entry")
			}
		}
		return nil
	}
	if err := collect(target.tree, "", 0); err != nil {
		return "", err
	}
	slices.Sort(dirs)
	for _, dir := range dirs {
		if err := ensureRealDir(card.root, localPath(stageRel+"/"+dir), 0o700); err != nil {
			return "", err
		}
	}
	slices.SortFunc(files, func(a, b extractFile) int { return strings.Compare(a.rel, b.rel) })
	var total int64
	for _, file := range files {
		total += file.size
		if total > maxSkillBytes {
			return "", fail("LIMIT_EXCEEDED", 413, "skill exceeds %d bytes", maxSkillBytes)
		}
		blob, err := object.GetBlob(source.repo.Storer, file.hash)
		if err != nil {
			return "", fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
		}
		if blob.Size != file.size || blob.Size > maxSkillBytes {
			return "", fail("SOURCE_UNAVAILABLE", 503, "repository object size changed")
		}
		reader, err := blob.Reader()
		if err != nil {
			return "", fail("SOURCE_UNAVAILABLE", 503, "repository object is unavailable")
		}
		perm := os.FileMode(0o600)
		if file.mode == filemode.Executable {
			perm = 0o700
		}
		rel := localPath(stageRel + "/" + file.rel)
		handle, err := card.root.OpenFile(rel, os.O_WRONLY|os.O_CREATE|os.O_EXCL, perm)
		if err != nil {
			_ = reader.Close()
			return "", internalError("could not create skill file", err)
		}
		written, copyErr := io.Copy(handle, io.LimitReader(reader, file.size+1))
		closeReaderErr := reader.Close()
		closeFileErr := handle.Close()
		if copyErr != nil || written != file.size || closeReaderErr != nil || closeFileErr != nil {
			return "", fail("SOURCE_UNAVAILABLE", 503, "could not extract skill file")
		}
		if err := card.root.Chmod(rel, perm); err != nil {
			return "", internalError("could not set skill file mode", err)
		}
	}
	stageAbs := filepath.Join(card.path, localPath(stageRel))
	skillData, present, err := readSkillFile(card.root, localPath(stageRel+"/SKILL.md"))
	if err != nil || !present {
		return "", fail("INVALID_SKILL", 422, "installed skill is missing a readable SKILL.md")
	}
	name, _, err := parseSkillMetadata(skillData)
	if err != nil || name != target.name {
		return "", fail("SOURCE_CHANGED", 409, "skill identity changed during extraction")
	}
	hash, size, err := hashDirectoryPath(stageAbs)
	if err != nil {
		if errors.Is(err, errSkillLimit) {
			return "", fail("LIMIT_EXCEEDED", 413, "skill exceeds %d bytes", maxSkillBytes)
		}
		if errors.Is(err, errSkillUnsafe) {
			return "", fail("UNSAFE_ENTRY", 422, "skill contains an unsafe entry")
		}
		return "", internalError("could not verify staged skill", err)
	}
	if size > maxSkillBytes {
		return "", fail("LIMIT_EXCEEDED", 413, "skill exceeds %d bytes", maxSkillBytes)
	}
	return hash, nil
}

func localPath(rel string) string {
	return filepath.FromSlash(rel)
}

// ensureRealDir creates a directory below root while rejecting symlinked components.
func ensureRealDir(root *os.Root, rel string, perm os.FileMode) error {
	if rel == "" || rel == "." {
		return nil
	}
	parts := strings.Split(rel, string(filepath.Separator))
	current := ""
	for _, part := range parts {
		if part == "" || part == "." || part == ".." {
			return fail("CARD_INVALID", 409, "invalid card path")
		}
		if current == "" {
			current = part
		} else {
			current = current + string(filepath.Separator) + part
		}
		info, err := root.Lstat(current)
		if err == nil {
			if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
				return fail("CARD_INVALID", 409, "card path component is not a real directory")
			}
			continue
		}
		if !errors.Is(err, os.ErrNotExist) {
			return internalError("could not inspect card directory", err)
		}
		if err := root.Mkdir(current, perm); err != nil && !errors.Is(err, os.ErrExist) {
			return internalError("could not create card directory", err)
		}
		info, err = root.Lstat(current)
		if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return fail("CARD_INVALID", 409, "card path component is not a real directory")
		}
	}
	return nil
}

func readSkillFile(root *os.Root, rel string) ([]byte, bool, error) {
	info, err := root.Lstat(rel)
	if errors.Is(err, os.ErrNotExist) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	if !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 {
		return nil, false, errors.New("SKILL.md is not a regular file")
	}
	if info.Size() > maxSkillMDBytes {
		return nil, false, errors.New("SKILL.md is too large")
	}
	handle, err := root.OpenFile(rel, os.O_RDONLY, 0)
	if err != nil {
		return nil, false, err
	}
	defer handle.Close()
	stat, err := handle.Stat()
	if err != nil {
		return nil, false, err
	}
	if !stat.Mode().IsRegular() || stat.Size() != info.Size() {
		return nil, false, errors.New("SKILL.md changed during read")
	}
	data, err := io.ReadAll(io.LimitReader(handle, maxSkillMDBytes+1))
	if err != nil {
		return nil, false, err
	}
	if len(data) > maxSkillMDBytes {
		return nil, false, errors.New("SKILL.md is too large")
	}
	return data, true, nil
}
