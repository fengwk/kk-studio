package search

import (
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"

	ignorealt "github.com/Sriram-PR/go-ignore"
	"github.com/bmatcuk/doublestar/v4"
)

const (
	// maxHintPaths caps sample paths returned in Not searched and ignore hints.
	maxHintPaths = 10
	// dirReadBatchSize bounds one ReadDir batch so cancellation and discovery budgets
	// are checked incrementally on large directories.
	dirReadBatchSize = 256
	// maxGitIgnoreFileBytes bounds one .gitignore or .git/info/exclude read.
	maxGitIgnoreFileBytes int64 = 1 << 20
	// maxTotalIgnoreBytes bounds combined ignore-rule bytes loaded for one directory scope.
	maxTotalIgnoreBytes int64 = 4 << 20
	// maxGitPointerFileBytes bounds .git gitdir pointer and commondir metadata reads.
	maxGitPointerFileBytes int64 = 64 << 10
)

// Discovery budgets are package variables so tests can verify exhaustion without creating
// hundreds of thousands of files. Defaults are sized for up to 64 concurrent daemon calls
// and the 15s default search timeout while keeping per-call discovery memory bounded.
var (
	maxDiscoveryDirEntries   = 200_000
	maxDiscoveryTotalEntries = 2_000_000
	maxDiscoveryPendingBytes = int64(32 << 20)
	maxDiscoveryDepth        = 1024
)

var errMetadataTooLarge = errors.New("git metadata file exceeds size limit")

type budgetExceededError struct {
	reason string
}

func (e *budgetExceededError) Error() string { return e.reason }

// walkResult summarizes the discovery metadata collected during one ordered traversal.
type walkResult struct {
	skipped      []string
	skippedCount int
	ignored      []string
	ignoredCount int
	timedOut     bool
	budgetReason string
}

type dirEntryLite struct {
	name string
	mode fs.FileMode
}

// dirBatchReader streams one directory's immediate entries in bounded batches, invoking onBatch
// until EOF or an early stop error.
type dirBatchReader func(ctx context.Context, dirPath string, onBatch func([]fs.DirEntry) error) error

func defaultDirReader(ctx context.Context, dirPath string, onBatch func([]fs.DirEntry) error) error {
	f, err := os.OpenFile(dirPath, os.O_RDONLY|dirOpenFlags, 0)
	if err != nil {
		return err
	}
	defer f.Close()
	for {
		if ctxErr := ctx.Err(); ctxErr != nil {
			return ctxErr
		}
		entries, readErr := f.ReadDir(dirReadBatchSize)
		if len(entries) > 0 {
			if err := onBatch(entries); err != nil {
				return err
			}
		}
		if errors.Is(readErr, io.EOF) {
			return nil
		}
		if readErr != nil {
			return readErr
		}
	}
}

// resolvedRoot is the physical search root after symlink resolution.
type resolvedRoot struct {
	path          string
	isDir         bool
	isGitMetadata bool
}

func resolveSearchRoot(root string) (resolvedRoot, error) {
	abs, err := filepath.Abs(root)
	if err != nil {
		return resolvedRoot{}, err
	}
	if abs, err = filepath.EvalSymlinks(abs); err != nil {
		return resolvedRoot{}, err
	}
	info, err := os.Stat(abs)
	if err != nil {
		return resolvedRoot{}, err
	}
	if !info.IsDir() && !info.Mode().IsRegular() {
		return resolvedRoot{}, ErrNotRegular
	}
	return resolvedRoot{path: abs, isDir: info.IsDir(), isGitMetadata: isGitMetadataPath(abs)}, nil
}

// walkOrdered visits matching files in exact pathLess order using bounded O(depth) directory
// frames and stops immediately when onFile returns stop=true, ctx ends, or a budget is exceeded.
func walkOrdered(ctx context.Context, root, glob string, readDir dirBatchReader, onFile func(rel string) (bool, error)) (walkResult, error) {
	if err := ctx.Err(); err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return walkResult{timedOut: true}, nil
		}
		return walkResult{}, err
	}
	resolved, err := resolveSearchRoot(root)
	if err != nil {
		return walkResult{}, err
	}
	if resolved.isGitMetadata {
		return walkResult{}, nil
	}
	if !resolved.isDir {
		_, err := onFile(filepath.ToSlash(resolved.path))
		if err != nil {
			if errors.Is(err, context.DeadlineExceeded) {
				return walkResult{timedOut: true}, nil
			}
			return walkResult{}, err
		}
		return walkResult{}, nil
	}
	if glob, err = normalizeFileGlob(glob); err != nil {
		return walkResult{}, err
	}
	if glob != "" {
		if _, err = doublestar.Match(glob, "probe"); err != nil {
			return walkResult{}, &PatternError{Kind: "glob", Err: err}
		}
	}

	w := &orderedWalker{
		ctx:     ctx,
		root:    resolved.path,
		glob:    glob,
		readDir: readDir,
		onFile:  onFile,
	}
	scope, matcher, err := initialIgnoreScope(resolved.path)
	if err != nil {
		var budgetErr *budgetExceededError
		if errors.As(err, &budgetErr) {
			w.result.budgetReason = budgetErr.reason
			return w.result, nil
		}
		return walkResult{}, err
	}
	if err := w.walkDir(resolved.path, "", scope, matcher, 0); err != nil {
		if errors.Is(err, errWalkStop) {
			return w.result, nil
		}
		if errors.Is(err, context.DeadlineExceeded) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
			w.result.timedOut = true
			return w.result, nil
		}
		if errors.Is(err, context.Canceled) || errors.Is(ctx.Err(), context.Canceled) {
			return walkResult{}, context.Canceled
		}
		var budgetErr *budgetExceededError
		if errors.As(err, &budgetErr) {
			w.result.budgetReason = budgetErr.reason
			return w.result, nil
		}
		return walkResult{}, err
	}
	if errors.Is(ctx.Err(), context.Canceled) {
		return walkResult{}, context.Canceled
	}
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		w.result.timedOut = true
	}
	return w.result, nil
}

var errWalkStop = errors.New("walk stopped")

type orderedWalker struct {
	ctx          context.Context
	root         string
	glob         string
	readDir      dirBatchReader
	onFile       func(rel string) (bool, error)
	totalEntries int
	pendingBytes int64
	result       walkResult
}

func initialIgnoreScope(root string) (string, *ignoreMatcher, error) {
	scope := nearestGitRoot(root)
	if scope == "" {
		scope = root
	}
	matcher, err := newIgnoreMatcherAtChecked(scope, root)
	if err != nil {
		return "", nil, err
	}
	// An explicitly selected ignored directory is the search boundary, not an ignored descendant.
	if matcher.Ignored(root, true) {
		scope = root
		matcher, err = newIgnoreMatcherAtChecked(scope, root)
		if err != nil {
			return "", nil, err
		}
	}
	return scope, matcher, nil
}

func (w *orderedWalker) walkDir(dirFullPath, dirRel, scope string, matcher *ignoreMatcher, depth int) error {
	if ctxErr := w.ctx.Err(); ctxErr != nil {
		return ctxErr
	}
	if depth > maxDiscoveryDepth {
		return &budgetExceededError{reason: fmt.Sprintf("directory depth exceeded the %d-level discovery budget", maxDiscoveryDepth)}
	}
	var items []dirEntryLite
	var dirBytes int64
	defer func() {
		w.pendingBytes -= dirBytes
	}()

	readErr := w.readDir(w.ctx, dirFullPath, func(batch []fs.DirEntry) error {
		for _, entry := range batch {
			w.totalEntries++
			if w.totalEntries > maxDiscoveryTotalEntries {
				return &budgetExceededError{reason: fmt.Sprintf("visited entries exceeded the %d-entry discovery budget", maxDiscoveryTotalEntries)}
			}
			if len(items) >= maxDiscoveryDirEntries {
				return &budgetExceededError{reason: fmt.Sprintf("directory entry count exceeded the %d-entry discovery budget", maxDiscoveryDirEntries)}
			}
			name := entry.Name()
			nameBytes := int64(len(name))
			if w.pendingBytes+nameBytes > maxDiscoveryPendingBytes {
				return &budgetExceededError{reason: fmt.Sprintf("buffered directory names exceeded the %d MiB discovery memory budget", maxDiscoveryPendingBytes/(1<<20))}
			}
			w.pendingBytes += nameBytes
			dirBytes += nameBytes
			items = append(items, dirEntryLite{name: name, mode: entry.Type()})
		}
		return nil
	})
	if readErr != nil {
		var budgetErr *budgetExceededError
		if errors.As(readErr, &budgetErr) || errors.Is(readErr, context.Canceled) || errors.Is(readErr, context.DeadlineExceeded) {
			return readErr
		}
		skippedPath := dirRel
		if skippedPath == "" {
			skippedPath = filepath.ToSlash(dirFullPath)
		}
		addBoundedPath(&w.result.skipped, &w.result.skippedCount, skippedPath, pathLess)
		return nil
	}

	// Sorting immediate entry names by strings.Compare visits the entire subtree in exact
	// segment-by-segment pathLess order without holding the full tree in memory.
	slices.SortFunc(items, func(a, b dirEntryLite) int {
		return strings.Compare(a.name, b.name)
	})

	for i := range items {
		if ctxErr := w.ctx.Err(); ctxErr != nil {
			return ctxErr
		}
		item := items[i]
		items[i].name = "" // Allow GC of already-visited names while descending deeper.
		if item.mode&os.ModeSymlink != 0 {
			continue
		}
		if item.name == ".git" {
			continue
		}
		rel := item.name
		if dirRel != "" {
			rel = dirRel + "/" + item.name
		}
		fullPath := filepath.Join(dirFullPath, item.name)
		if item.mode.IsDir() {
			if matcher.Ignored(fullPath, true) {
				addBoundedPath(&w.result.ignored, &w.result.ignoredCount, filepath.ToSlash(fullPath)+"/", stringLess)
				continue
			}
			childScope, childMatcher, err := w.enterDir(fullPath, scope, matcher)
			if err != nil {
				return err
			}
			if err := w.walkDir(fullPath, rel, childScope, childMatcher, depth+1); err != nil {
				return err
			}
			continue
		}
		if matcher.Ignored(fullPath, false) {
			if w.glob == "" || globMatch(w.glob, rel) {
				addBoundedPath(&w.result.ignored, &w.result.ignoredCount, filepath.ToSlash(fullPath), stringLess)
			}
			continue
		}
		if w.glob == "" || globMatch(w.glob, rel) {
			if !item.mode.IsRegular() {
				addBoundedPath(&w.result.skipped, &w.result.skippedCount, rel, pathLess)
				continue
			}
			stop, err := w.onFile(rel)
			if err != nil {
				return err
			}
			if stop {
				return errWalkStop
			}
		}
	}
	return nil
}

func (w *orderedWalker) enterDir(fullPath, parentScope string, parentMatcher *ignoreMatcher) (string, *ignoreMatcher, error) {
	isRepository := hasGitMarker(fullPath)
	scope, matcher := parentScope, parentMatcher
	if isRepository {
		scope = fullPath
	}
	localIgnore, readErr := readBoundedFile(filepath.Join(fullPath, ".gitignore"), maxGitIgnoreFileBytes)
	if errors.Is(readErr, errMetadataTooLarge) {
		return "", nil, &budgetExceededError{reason: fmt.Sprintf("ignore file %s exceeds the %d MiB size limit", filepath.ToSlash(filepath.Join(fullPath, ".gitignore")), maxGitIgnoreFileBytes/(1<<20))}
	}
	if isRepository || (readErr == nil && len(localIgnore) > 0) {
		next, err := newIgnoreMatcherAtChecked(scope, fullPath)
		if err != nil {
			return "", nil, err
		}
		matcher = next
	}
	return scope, matcher, nil
}

// ErrNotRegular rejects a special file supplied as a search target.
var ErrNotRegular = errors.New("path is not a regular file")

// Discovery cannot prevent a FIFO swap before open. Open nonblocking on Unix
// and verify the handle itself before passing it to any reader.
func openRegular(path string) (*os.File, os.FileInfo, error) {
	f, err := os.OpenFile(path, os.O_RDONLY|searchOpenFlags, 0)
	if err != nil {
		return nil, nil, err
	}
	info, err := f.Stat()
	if err == nil && !info.Mode().IsRegular() {
		err = ErrNotRegular
	}
	if err != nil {
		f.Close()
		return nil, nil, err
	}
	return f, info, nil
}

func readBoundedFile(path string, maxBytes int64) ([]byte, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, ErrNotRegular
	}
	return readOpenedBoundedFile(path, maxBytes)
}

// Git follows info/exclude, gitdir pointers and commondir symlinks, but not .gitignore symlinks.
func readLinkedBoundedFile(path string, maxBytes int64) ([]byte, error) {
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		return nil, err
	}
	return readBoundedFile(resolved, maxBytes)
}

func readOpenedBoundedFile(path string, maxBytes int64) ([]byte, error) {
	f, info, err := openRegular(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if info.Size() > maxBytes {
		return nil, errMetadataTooLarge
	}
	data, err := io.ReadAll(io.LimitReader(f, maxBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxBytes {
		return nil, errMetadataTooLarge
	}
	return data, nil
}

func isGitMetadataPath(path string) bool {
	for _, part := range strings.Split(filepath.ToSlash(path), "/") {
		if part == ".git" {
			return true
		}
	}
	return false
}

// normalizeFileGlob removes only leading ./ segments from the pattern body, never from path.
func normalizeFileGlob(pattern string) (string, error) {
	body := strings.TrimLeft(pattern, "!")
	if !strings.HasPrefix(body, "./") {
		return pattern, nil
	}
	negation := pattern[:len(pattern)-len(body)]
	for strings.HasPrefix(body, "./") {
		body = body[2:]
	}
	if body == "" {
		return "", &PatternError{Kind: "glob", Err: errors.New("expected a pattern after './'; put the directory in path")}
	}
	// ./!name refers to a filename, not a newly introduced negation operator.
	if strings.HasPrefix(body, "!") {
		body = `\` + body
	}
	return negation + body, nil
}

func globMatch(pattern, rel string) bool {
	if strings.HasPrefix(pattern, "!") {
		return !globMatch(pattern[1:], rel)
	}
	if !strings.Contains(pattern, "/") {
		return doublestar.MatchUnvalidated("**/"+pattern, rel) || doublestar.MatchUnvalidated(pattern, filepath.Base(rel))
	}
	return doublestar.MatchUnvalidated(pattern, rel)
}

// pathLess orders paths segment by segment, so "a/b" precedes "a-c" the way rg --sort path does.
func pathLess(a, b string) bool {
	for ia, ib := 0, 0; ; {
		ea, eb := strings.IndexByte(a[ia:], '/'), strings.IndexByte(b[ib:], '/')
		if ea < 0 {
			ea = len(a) - ia
		}
		if eb < 0 {
			eb = len(b) - ib
		}
		ca, cb := a[ia:ia+ea], b[ib:ib+eb]
		if cmp := strings.Compare(ca, cb); cmp != 0 {
			return cmp < 0
		}
		if ea != eb {
			return ea < eb
		}
		endA, endB := ia+ea == len(a), ib+eb == len(b)
		if endA || endB {
			return endA && !endB
		}
		ia, ib = ia+ea+1, ib+eb+1
	}
}

// ignoreMatcher applies the ignore rules of one repository scope to a directory.
type ignoreMatcher struct {
	root    string
	matcher *ignorealt.Matcher
}

func (m *ignoreMatcher) Ignored(path string, isDir bool) bool {
	rel, err := filepath.Rel(m.root, path)
	return err == nil && m.matcher.Match(filepath.ToSlash(rel), isDir)
}

func nearestGitRoot(path string) string {
	for p := path; ; p = filepath.Dir(p) {
		if hasGitMarker(p) {
			return p
		}
		if filepath.Dir(p) == p {
			return ""
		}
	}
}

func hasGitMarker(directory string) bool {
	return findGitDir(directory) != ""
}

func findGitDir(root string) string {
	marker := filepath.Join(root, ".git")
	info, err := os.Stat(marker)
	if err != nil {
		return ""
	}
	if info.IsDir() {
		if validGitDir(marker) {
			return marker
		}
		return ""
	}
	if !info.Mode().IsRegular() {
		return ""
	}
	b, err := readLinkedBoundedFile(marker, maxGitPointerFileBytes)
	if err != nil {
		return ""
	}
	value := strings.TrimSpace(string(b))
	if !strings.HasPrefix(value, "gitdir:") {
		return ""
	}
	gitDir := strings.TrimSpace(strings.TrimPrefix(value, "gitdir:"))
	if !filepath.IsAbs(gitDir) {
		gitDir = filepath.Join(root, gitDir)
	}
	gitDir = filepath.Clean(gitDir)
	if validGitDir(gitDir) {
		return gitDir
	}
	return ""
}

func validGitDir(gitDir string) bool {
	if _, err := os.Stat(filepath.Join(gitDir, "HEAD")); err != nil {
		return false
	}
	commonDir := gitDir
	commonFile := filepath.Join(gitDir, "commondir")
	if _, err := os.Lstat(commonFile); err == nil {
		b, err := readLinkedBoundedFile(commonFile, maxGitPointerFileBytes)
		if err != nil {
			return false
		}
		value := strings.TrimSpace(string(b))
		if value == "" {
			return false
		}
		if !filepath.IsAbs(value) {
			value = filepath.Join(gitDir, value)
		}
		commonDir = filepath.Clean(value)
	} else if !errors.Is(err, fs.ErrNotExist) {
		return false
	}
	for _, name := range []string{"objects", "refs"} {
		info, err := os.Stat(filepath.Join(commonDir, name))
		if err != nil || !info.IsDir() {
			return false
		}
	}
	return true
}

// newIgnoreMatcherAt builds a directory-scoped matcher (retained for unit tests).
func newIgnoreMatcherAt(baseRoot, directory string) *ignoreMatcher {
	m, err := newIgnoreMatcherAtChecked(baseRoot, directory)
	if err != nil {
		return &ignoreMatcher{root: baseRoot, matcher: ignorealt.New()}
	}
	return m
}

// newIgnoreMatcherAtChecked builds an immutable directory-scoped matcher under bounded ignore-file
// budgets and returns a budget error if any ignore rule file exceeds its size limit.
func newIgnoreMatcherAtChecked(baseRoot, directory string) (*ignoreMatcher, error) {
	m := &ignoreMatcher{root: baseRoot, matcher: ignorealt.New()}
	var loadedBytes int64
	addRules := func(rel, sourcePath string, data []byte) error {
		loadedBytes += int64(len(data))
		if loadedBytes > maxTotalIgnoreBytes {
			return &budgetExceededError{reason: fmt.Sprintf("ignore rules for %s exceed the %d MiB budget", filepath.ToSlash(sourcePath), maxTotalIgnoreBytes/(1<<20))}
		}
		m.matcher.AddPatterns(rel, data)
		return nil
	}
	if gitDir := findGitDir(baseRoot); gitDir != "" {
		common := gitDir
		if b, err := readLinkedBoundedFile(filepath.Join(gitDir, "commondir"), maxGitPointerFileBytes); err == nil {
			value := strings.TrimSpace(string(b))
			if value != "" {
				if !filepath.IsAbs(value) {
					value = filepath.Join(gitDir, value)
				}
				common = filepath.Clean(value)
			}
		}
		for _, dir := range []string{common, gitDir} {
			excludePath := filepath.Join(dir, "info", "exclude")
			b, err := readLinkedBoundedFile(excludePath, maxGitIgnoreFileBytes)
			if errors.Is(err, errMetadataTooLarge) {
				return nil, &budgetExceededError{reason: fmt.Sprintf("ignore file %s exceeds the %d MiB size limit", filepath.ToSlash(excludePath), maxGitIgnoreFileBytes/(1<<20))}
			}
			if err == nil {
				if err := addRules("", excludePath, b); err != nil {
					return nil, err
				}
				break
			}
		}
	}
	for _, p := range directoryChain(baseRoot, directory) {
		ignorePath := filepath.Join(p, ".gitignore")
		b, err := readBoundedFile(ignorePath, maxGitIgnoreFileBytes)
		if errors.Is(err, errMetadataTooLarge) {
			return nil, &budgetExceededError{reason: fmt.Sprintf("ignore file %s exceeds the %d MiB size limit", filepath.ToSlash(ignorePath), maxGitIgnoreFileBytes/(1<<20))}
		}
		if err == nil {
			rel, _ := filepath.Rel(baseRoot, p)
			if rel == "." {
				rel = ""
			}
			if err := addRules(filepath.ToSlash(rel), ignorePath, b); err != nil {
				return nil, err
			}
		}
	}
	return m, nil
}

// directoryChain lists directory and its ancestors up to baseRoot, shallowest first, so that the
// rules of an outer directory are added before the ones that override them.
func directoryChain(baseRoot, directory string) []string {
	var chain []string
	for p := directory; ; p = filepath.Dir(p) {
		chain = append(chain, p)
		if p == baseRoot || filepath.Dir(p) == p {
			break
		}
	}
	for left, right := 0, len(chain)-1; left < right; left, right = left+1, right-1 {
		chain[left], chain[right] = chain[right], chain[left]
	}
	return chain
}
