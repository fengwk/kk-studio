package lsp

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

const (
	available     = "AVAILABLE"
	notInstalled  = "NOT_INSTALLED"
	unavailable   = "UNAVAILABLE"
	managedSource = "MANAGED"
	systemSource  = "SYSTEM"
	maxDownload   = 1 << 30

	installPrefix   = ".install-"
	uninstallPrefix = ".uninstall-"
)

// ErrInUse indicates that a query or startup prevents uninstall (LSP_IN_USE).
var ErrInUse = errors.New("LSP_IN_USE")

func validDigest(value string) bool {
	decoded, err := hex.DecodeString(value)
	return err == nil && len(decoded) == sha256.Size && value == strings.ToLower(value)
}

func (a asset) valid() bool {
	if a.Version == "" {
		return a.URL == "" && a.SHA256 == "" && a.Entry == "" && a.Format == "" && a.Runtime == "" && a.TSServerPath == "" && len(a.Args) == 0
	}
	if a.TSServerPath != "" && (!archivePath(a.TSServerPath) || a.Runtime != "kk-node") {
		return false
	}
	u, err := url.Parse(a.URL)
	return err == nil && u.Host != "" && u.User == nil && u.Scheme == "https" && validDigest(a.SHA256) && archivePath(a.Entry) && (a.Format == "zip" || a.Format == "tar.gz")
}

func (c *localCatalog) serviceDir(e *localEntry) string { return filepath.Join(c.root, e.server.ID) }
func (c *localCatalog) packageDir(e *localEntry) string {
	return filepath.Join(c.serviceDir(e), e.asset.SHA256)
}

// directory checks the actual directory entry, not a symlink target.
func directory(path string) error {
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return errors.New("LSP storage entry is not a directory")
	}
	return nil
}

func (c *localCatalog) resolve(ctx context.Context, e *localEntry) (ServerInfo, ServerConfig) {
	s := cloneServer(e.server)
	info := ServerInfo{ID: s.ID, Extensions: s.Extensions, Status: unavailable}
	if e.asset.Version != "" {
		var err error
		for _, dir := range []string{c.root, c.serviceDir(e), c.packageDir(e)} {
			if err = directory(dir); err != nil {
				break
			}
		}
		if !errors.Is(err, fs.ErrNotExist) {
			info.Source, info.Version = managedSource, e.asset.Version
			if err == nil {
				var command []string
				command, info.Reason = e.managedCommand(ctx, c.packageDir(e), true)
				if info.Reason == "" {
					s.Command = command
					s.managedClangd = s.ID == "clangd"
					if e.asset.Runtime == "kk-node" {
						if s.Env == nil {
							s.Env = make(map[string]string)
						}
						s.Env["NODE_OPTIONS"], s.Env["NODE_PATH"] = "", ""
					}
					if e.asset.TSServerPath != "" {
						s.tsserverPath = e.asset.tsserverPath(c.packageDir(e))
					}
					info.Status = available
				}
			} else {
				info.Reason = "INTEGRITY_FAILED"
			}
			return info, s
		}
	}
	if e.system.Path != "" {
		path, err := filepath.EvalSymlinks(e.system.Path)
		if !errors.Is(err, fs.ErrNotExist) {
			info.Source, info.Version = systemSource, e.system.Version
			if err != nil || path != filepath.Clean(e.system.Path) || !isExecutable(path) {
				info.Reason = "ENTRY_INVALID"
				return info, s
			}
			digest, err := fileDigest(ctx, path)
			if err != nil || digest != e.system.SHA256 {
				info.Reason = "INTEGRITY_FAILED"
				return info, s
			}
			if !e.hasTools() {
				info.Reason = "RUNTIME_MISSING"
				return info, s
			}
			s.Command[0] = path
			info.Status = available
			return info, s
		}
	}
	switch {
	case e.asset.Version == "" || c.client == nil:
		info.Reason = "NO_INSTALL_PLAN"
	case !e.hasTools() || e.asset.Runtime != "" && !isExecutable(e.tools[e.asset.Runtime]):
		info.Reason = "RUNTIME_MISSING"
	default:
		info.Status = notInstalled
	}
	return info, s
}

func isExecutable(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular() && (runtime.GOOS == "windows" || info.Mode().Perm()&0111 != 0)
}

func (e *localEntry) hasTools() bool {
	for _, tool := range e.requires {
		approved, err := filepath.EvalSymlinks(e.tools[tool])
		if e.tools[tool] == "" || err != nil {
			return false
		}
		actual, ok := e.resolver.Resolve(tool)
		if !ok || actual != approved {
			return false
		}
	}
	return true
}

func (a asset) tsserverPath(dir string) string {
	return filepath.Join(dir, "payload", filepath.FromSlash(a.TSServerPath))
}

func (e *localEntry) managedCommand(ctx context.Context, dir string, verify bool) ([]string, string) {
	payload := filepath.Join(dir, "payload")
	if err := directory(payload); err != nil {
		return nil, "INTEGRITY_FAILED"
	}
	if verify {
		seal := filepath.Join(dir, "digest")
		stat, err := os.Lstat(seal)
		if err != nil || !stat.Mode().IsRegular() || stat.Size() != 129 {
			return nil, "INTEGRITY_FAILED"
		}
		want, err := os.ReadFile(seal)
		if err != nil {
			return nil, "INTEGRITY_FAILED"
		}
		got, err := treeDigest(ctx, payload)
		if err != nil || e.asset.SHA256+"\n"+got != string(want) {
			return nil, "INTEGRITY_FAILED"
		}
	}
	entry := filepath.Join(payload, filepath.FromSlash(e.asset.Entry))
	info, err := os.Lstat(entry)
	if err != nil || !info.Mode().IsRegular() {
		return nil, "ENTRY_INVALID"
	}
	if !e.hasTools() {
		return nil, "RUNTIME_MISSING"
	}
	if e.asset.TSServerPath != "" {
		stat, err := os.Lstat(e.asset.tsserverPath(dir))
		if err != nil || !stat.Mode().IsRegular() {
			return nil, "ENTRY_INVALID"
		}
	}
	command := []string{entry}
	if e.asset.Runtime != "" {
		tool := e.tools[e.asset.Runtime]
		if !isExecutable(tool) {
			return nil, "RUNTIME_MISSING"
		}
		command = []string{tool, entry}
	} else if !isExecutable(entry) {
		return nil, "ENTRY_INVALID"
	}
	return append(command, e.asset.Args...), ""
}

// Install selects the daemon-pinned asset for id. The caller authorizes use of
// the environment; no owner privilege is required for installation.
func (s *Service) Install(ctx context.Context, id string) (info ServerInfo, changed bool, err error) {
	ctx, finish := s.operationContext(ctx)
	defer finish()
	s.mu.RLock()
	defer s.mu.RUnlock()
	if s.current.service == nil {
		return info, false, errors.New("LSP closed")
	}
	c, e, err := s.current.service.lookup(id)
	if err != nil {
		return info, false, err
	}
	if err = e.lock(ctx); err != nil {
		return info, false, err
	}
	defer e.unlock()
	info, _ = c.resolve(ctx, e)
	if err = ctx.Err(); err != nil {
		return info, false, err
	}
	if info.Status == available {
		return info, false, nil
	}
	if info.Source == managedSource || e.asset.Version == "" || c.client == nil {
		return info, false, fmt.Errorf("LSP server %q cannot be installed: %s", id, info.Reason)
	}
	if !e.hasTools() || e.asset.Runtime != "" && !isExecutable(e.tools[e.asset.Runtime]) {
		return info, false, errors.New("LSP runtime is missing")
	}
	for _, dir := range []string{c.root, c.serviceDir(e)} {
		if err = os.Mkdir(dir, 0700); err != nil && !errors.Is(err, fs.ErrExist) {
			return info, false, err
		}
		if err = directory(dir); err != nil {
			return info, false, err
		}
	}
	stage, err := os.MkdirTemp(c.root, installPrefix)
	if err != nil {
		return info, false, err
	}
	defer func() {
		if stage != "" {
			err = errors.Join(err, os.RemoveAll(stage))
		}
	}()
	if err = c.prepare(ctx, e, stage); err != nil {
		return info, false, err
	}
	if err = ctx.Err(); err != nil {
		return info, false, err
	}
	if err = os.Rename(stage, c.packageDir(e)); err != nil {
		return info, false, err
	}
	stage = ""
	info.Source, info.Version, info.Status, info.Reason = managedSource, e.asset.Version, available, ""
	return info, true, nil
}

func (c *localCatalog) prepare(ctx context.Context, e *localEntry, stage string) error {
	archive := filepath.Join(stage, "archive")
	if err := c.download(ctx, e.asset, archive); err != nil {
		return err
	}
	payload := filepath.Join(stage, "payload")
	if err := os.Mkdir(payload, 0700); err != nil {
		return err
	}
	if err := extract(ctx, e.asset.Format, archive, payload); err != nil {
		return fmt.Errorf("LSP package extraction failed: %w", err)
	}
	if err := os.Remove(archive); err != nil {
		return err
	}
	if _, reason := e.managedCommand(ctx, stage, false); reason != "" {
		return errors.New(reason)
	}
	digest, err := treeDigest(ctx, payload)
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(stage, "digest"), []byte(e.asset.SHA256+"\n"+digest), 0600)
}

func (c *localCatalog) download(ctx context.Context, a asset, archive string) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, a.URL, nil)
	if err != nil {
		return errors.New("invalid LSP download request")
	}
	client := *c.client
	client.CheckRedirect = func(next *http.Request, via []*http.Request) error {
		if next.URL.Scheme != "https" || next.URL.User != nil {
			return errors.New("LSP download redirect requires HTTPS")
		}
		if c.client.CheckRedirect != nil {
			return c.client.CheckRedirect(next, via)
		}
		if len(via) >= 10 {
			return errors.New("too many LSP download redirects")
		}
		return nil
	}
	response, err := client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return errors.New("LSP download failed")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("LSP download returned HTTP %d", response.StatusCode)
	}
	out, err := os.OpenFile(archive, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	h := sha256.New()
	n, copyErr := io.Copy(io.MultiWriter(out, h), io.LimitReader(contextReader{ctx, response.Body}, maxDownload+1))
	err = errors.Join(copyErr, out.Close())
	// A body read interrupted after contextReader's check can return a transport error or EOF.
	if ctxErr := ctx.Err(); ctxErr != nil && !errors.Is(err, ctxErr) {
		return errors.Join(err, ctxErr)
	}
	if err != nil {
		return err
	}
	if n > maxDownload || hex.EncodeToString(h.Sum(nil)) != a.SHA256 {
		return errors.New("LSP package checksum mismatch or size limit exceeded")
	}
	return nil
}

// Uninstall is an owner-only operation. The IPC layer must verify Owner using
// trusted authorization before calling this method. It never removes system tools.
func (s *Service) Uninstall(ctx context.Context, id string) (info ServerInfo, changed bool, err error) {
	ctx, finish := s.operationContext(ctx)
	defer finish()
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, old := range s.retired {
		if !generationClosed(old) {
			return info, false, ErrInUse
		}
	}
	if s.current.service == nil {
		return info, false, errors.New("LSP closed")
	}
	c, e, err := s.current.service.lookup(id)
	if err != nil {
		return info, false, err
	}
	if err = e.lock(ctx); err != nil {
		return info, false, err
	}
	defer e.unlock()
	for _, dir := range []string{c.root, c.serviceDir(e)} {
		if err = directory(dir); errors.Is(err, fs.ErrNotExist) {
			info, _ = c.resolve(ctx, e)
			return info, false, ctx.Err()
		} else if err != nil {
			return info, false, err
		}
	}
	contents, err := os.ReadDir(c.serviceDir(e))
	if err != nil {
		return info, false, err
	}
	if len(contents) == 0 {
		info, _ = c.resolve(ctx, e)
		return info, false, ctx.Err()
	}
	if !e.query.TryLock() {
		return info, false, ErrInUse
	}
	defer e.query.Unlock()
	if err = s.current.service.Pool.stopServer(ctx, id); err != nil {
		return info, false, err
	}
	trash, err := os.MkdirTemp(c.root, uninstallPrefix)
	if err != nil {
		return info, false, err
	}
	defer func() { err = errors.Join(err, os.RemoveAll(trash)) }()
	if err = ctx.Err(); err != nil {
		return info, false, err
	}
	if err = os.Rename(c.serviceDir(e), filepath.Join(trash, "removed")); err != nil {
		return info, false, err
	}
	info, _ = c.resolve(context.WithoutCancel(ctx), e)
	return info, true, nil
}

func fileDigest(ctx context.Context, path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	_, err = io.Copy(h, contextReader{ctx, f})
	return hex.EncodeToString(h.Sum(nil)), err
}

func treeDigest(ctx context.Context, path string) (string, error) {
	h := sha256.New()
	err := filepath.WalkDir(path, func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if entry.IsDir() {
			return nil
		}
		info, err := entry.Info()
		if err != nil {
			return err
		}
		if !info.Mode().IsRegular() {
			return errors.New("invalid LSP payload entry")
		}
		rel, err := filepath.Rel(path, name)
		if err != nil {
			return err
		}
		digest, err := fileDigest(ctx, name)
		if err != nil {
			return err
		}
		fmt.Fprintf(h, "%q %o %s\n", filepath.ToSlash(rel), info.Mode().Perm(), digest)
		return nil
	})
	return hex.EncodeToString(h.Sum(nil)), err
}

type contextReader struct {
	ctx context.Context
	r   io.Reader
}

func (r contextReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.r.Read(p)
}
