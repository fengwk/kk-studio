package documentstore

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"unicode/utf8"
)

type privateDir struct {
	path   string
	info   os.FileInfo
	daemon bool
}

func (d privateDir) allows(relative string) bool {
	if !d.daemon {
		return false
	}
	parts := strings.Split(relative, string(filepath.Separator))
	// workspace.Manager stores ordinary user files at workspaces/<session>/threads/<thread>/.
	// The bare repository, markers and other state beside them remain private.
	if len(parts) < 5 || parts[0] != "workspaces" || parts[2] != "threads" ||
		!positiveDecimal(parts[1]) || !positiveDecimal(parts[3]) {
		return false
	}
	return !privateComponents(parts[4:], true)
}

func positiveDecimal(text string) bool {
	n, err := strconv.ParseInt(text, 10, 64)
	return err == nil && n > 0 && strconv.FormatInt(n, 10) == text
}

func privateComponents(parts []string, worktree bool) bool {
	for _, part := range parts {
		if runtime.GOOS == "windows" {
			part = strings.TrimRight(part, " .")
		}
		if strings.EqualFold(part, ".kk-studio") || strings.EqualFold(part, ".kk-studio-git-control") ||
			worktree && strings.EqualFold(part, ".git") {
			return true
		}
	}
	return false
}

// namedPrivacy distinguishes a managed user path from a private path, or a path
// outside this Daemon's roots. Only a managed path may bypass the outer
// .kk-studio ancestor (where the Daemon itself is normally installed).
func (s *Store) namedPrivacy(path string) (managed, blocked bool) {
	for _, dir := range s.private {
		if rel, err := filepath.Rel(dir.path, path); err == nil && filepath.IsLocal(rel) {
			if !dir.allows(rel) {
				return false, true
			}
			managed = true
		}
	}
	return managed, false
}

func (s *Store) privateName(path string) bool {
	managed, blocked := s.namedPrivacy(path)
	return blocked || !managed && privateComponents(strings.Split(path, string(filepath.Separator)), false)
}

func (s *Store) privatePath(path string) bool {
	managed, blocked := s.namedPrivacy(path)
	if blocked {
		return true
	}
	// Directory identity catches alternate spellings and links to a private root.
	for p := filepath.Dir(path); p != filepath.Dir(p); p = filepath.Dir(p) {
		if info, err := os.Stat(p); err == nil {
			for _, dir := range s.private {
				if !os.SameFile(dir.info, info) {
					continue
				}
				rel, err := filepath.Rel(p, path)
				if err != nil || !dir.allows(rel) {
					return true
				}
				managed = true
			}
		}
	}
	return !managed && privateComponents(strings.Split(path, string(filepath.Separator)), false)
}

// AllowsPath is a path-only check for draft announcements. Resolve the existing
// prefix so even a removed document can be listed, but never follow a dangling
// alias. It does not authorize a connection or guarantee a regular file.
func (s *Store) AllowsPath(path string) bool {
	if !validPath(path) || s.privatePath(path) {
		return false
	}
	for p := path; ; p = filepath.Dir(p) {
		if _, err := os.Lstat(p); errors.Is(err, fs.ErrNotExist) && p != filepath.Dir(p) {
			continue
		} else if err != nil {
			return false
		}
		canonical, err := filepath.EvalSymlinks(p)
		if err != nil {
			return false
		}
		rel, err := filepath.Rel(p, path)
		return err == nil && !s.privatePath(filepath.Join(canonical, rel))
	}
}

func validPath(p string) bool {
	return filepath.IsAbs(p) && filepath.Clean(p) == p && utf8.ValidString(p) && !strings.ContainsRune(p, 0) &&
		(runtime.GOOS != "windows" || !strings.HasPrefix(p, `\\.\`) && !strings.HasPrefix(p, `\\?\`) &&
			!strings.ContainsRune(p[len(filepath.VolumeName(p)):], ':'))
}
