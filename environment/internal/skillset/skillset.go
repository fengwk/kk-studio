// Package skillset discovers skill metadata files below a skills directory.
// Only metadata is cached by content digest; the directory tree and files are
// enumerated and read on every scan so edits and removals are visible.
package skillset

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"unicode"
	"unicode/utf8"

	"go.yaml.in/yaml/v3"
)

const (
	maxSkills              = 128
	maxSkillNameCodePoints = 128
	maxEntries             = 512
	maxSkillBytes          = 64 << 10
)

// File is one valid skill found in a skills directory. Location is the absolute
// path of its SKILL.md file.
type File struct {
	Name        string
	Description string
	Location    string
}

type metadata struct {
	name        string
	description string
}

var metadataCache struct {
	mu      sync.Mutex
	entries map[[sha256.Size]byte]metadata
}

// ValidName reports whether s is a canonical skill name: 1-128 Unicode code
// points without surrounding whitespace, control characters, or line breaks.
func ValidName(s string) bool {
	if s == "" || !utf8.ValidString(s) || strings.TrimSpace(s) != s {
		return false
	}
	count := 0
	for _, r := range s {
		count++
		if count > maxSkillNameCodePoints || unicode.IsControl(r) || r == '\u2028' || r == '\u2029' {
			return false
		}
	}
	return count > 0
}

// Parse parses one SKILL.md byte slice and returns its metadata without a
// location. It enforces the same bounded size, UTF-8, and name constraints as
// Scan and shares the content-digest metadata cache.
func Parse(data []byte) (File, error) {
	if len(data) > maxSkillBytes {
		return File{}, fmt.Errorf("exceeds %d bytes", maxSkillBytes)
	}
	if !utf8.Valid(data) {
		return File{}, errors.New("not valid UTF-8")
	}
	parsed, err := parseMetadata(data)
	if err != nil {
		return File{}, err
	}
	return File{Name: parsed.name, Description: parsed.description}, nil
}

// Scan enumerates root, which must be an absolute skills directory path, and
// returns valid skills ordered by directory entry name. A missing root is
// empty. Invalid entries are diagnosed and skipped; an inaccessible or escaping
// root and root-wide entry or skill limits are errors.
func Scan(root string) ([]File, error) {
	if !filepath.IsAbs(root) || strings.ContainsRune(root, 0) {
		return nil, errors.New("skill root must be an absolute path")
	}
	rootPath := filepath.Clean(root)
	dir, ok, err := openSkillsRoot(rootPath)
	if err != nil || !ok {
		return []File{}, err
	}
	defer dir.Close()
	return scanRoot(dir, rootPath)
}

// ScanRoot scans an already opened skills directory without reopening its
// path, so a confined *os.Root stays confined even if a parent symlink changes.
// The caller owns root and must close it.
func ScanRoot(root *os.Root) ([]File, error) {
	if root == nil {
		return nil, errors.New("skill root is required")
	}
	rootPath := root.Name()
	if !filepath.IsAbs(rootPath) || strings.ContainsRune(rootPath, 0) {
		return nil, errors.New("skill root must be an absolute path")
	}
	return scanRoot(root, filepath.Clean(rootPath))
}

func scanRoot(dir *os.Root, rootPath string) ([]File, error) {
	handle, err := dir.Open(".")
	if err != nil {
		return nil, err
	}
	defer handle.Close()
	entries, err := handle.ReadDir(maxEntries + 1)
	if err != nil && !errors.Is(err, io.EOF) {
		return nil, err
	}
	if len(entries) > maxEntries {
		return nil, fmt.Errorf("skill root %q exceeds %d directory entries", rootPath, maxEntries)
	}
	slices.SortFunc(entries, func(a, b os.DirEntry) int { return strings.Compare(a.Name(), b.Name()) })
	files := []File{}
	names := make(map[string]struct{})
	for _, entry := range entries {
		isDir := entry.IsDir()
		if entry.Type()&os.ModeSymlink != 0 {
			info, err := dir.Stat(entry.Name())
			if err != nil {
				logDiagnostic("resolve", filepath.Join(rootPath, entry.Name()), err)
				continue
			}
			isDir = info.IsDir()
		}
		if !isDir {
			continue
		}
		relativeFile := filepath.Join(entry.Name(), "SKILL.md")
		location := filepath.Join(rootPath, relativeFile)
		data, present, err := ReadFile(dir, relativeFile, maxSkillBytes, true)
		if err != nil {
			logDiagnostic("read", location, err)
			continue
		}
		if !present {
			continue
		}
		parsed, err := Parse(data)
		if err != nil {
			logDiagnostic("parse", location, err)
			continue
		}
		if _, duplicate := names[parsed.Name]; duplicate {
			logDiagnostic("duplicate", location, fmt.Errorf("duplicate skill name %q in skill root %q", parsed.Name, rootPath))
			continue
		}
		if len(files) == maxSkills {
			return nil, fmt.Errorf("skill root %q exceeds %d skills", rootPath, maxSkills)
		}
		names[parsed.Name] = struct{}{}
		parsed.Location = location
		files = append(files, parsed)
	}
	return files, nil
}

// openSkillsRoot confines a symlinked root to its parent directory and treats
// an absent root as empty. A dangling or escaping link is an error.
func openSkillsRoot(root string) (*os.Root, bool, error) {
	parentPath, base := filepath.Dir(root), filepath.Base(root)
	if parentPath == root {
		dir, err := os.OpenRoot(root)
		if errors.Is(err, os.ErrNotExist) {
			return nil, false, nil
		}
		if err != nil {
			return nil, false, fmt.Errorf("open skill root %q: %w", root, err)
		}
		return dir, true, nil
	}
	parent, err := os.OpenRoot(parentPath)
	if errors.Is(err, os.ErrNotExist) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, fmt.Errorf("open skill root %q: %w", root, err)
	}
	dir, err := parent.OpenRoot(base)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			if _, linkErr := parent.Lstat(base); errors.Is(linkErr, os.ErrNotExist) {
				parent.Close()
				return nil, false, nil
			}
		}
		parent.Close()
		return nil, false, fmt.Errorf("open skill root %q: %w", root, err)
	}
	parent.Close()
	return dir, true, nil
}

func logDiagnostic(operation, path string, err error) {
	slog.Warn("agent skill entry ignored", "operation", operation, "path", path, "error", err)
}

// ReadFile reads a regular UTF-8 file with a byte limit. When root is non-nil
// the path is resolved inside the confined root; otherwise it is an ordinary
// host path. An absent optional file returns present=false.
func ReadFile(root *os.Root, path string, limit int, optional bool) ([]byte, bool, error) {
	stat, lstat, open := os.Stat, os.Lstat, os.OpenFile
	if root != nil {
		stat, lstat, open = root.Stat, root.Lstat, root.OpenFile
	}
	info, err := stat(path)
	if optional && errors.Is(err, os.ErrNotExist) {
		// A dangling link at the file or its containing directory is not an absent source.
		if _, linkErr := lstat(path); errors.Is(linkErr, os.ErrNotExist) {
			parent := filepath.Dir(path)
			if info, linkErr := lstat(parent); linkErr == nil && info.Mode()&os.ModeSymlink != 0 {
				if _, parentErr := stat(parent); parentErr != nil {
					return nil, false, parentErr
				}
			}
			return nil, false, nil
		}
	}
	if err != nil {
		return nil, false, err
	}
	if !info.Mode().IsRegular() {
		return nil, false, errors.New("not a regular file")
	}
	file, err := open(path, readFlags, 0)
	if err != nil {
		return nil, false, err
	}
	defer file.Close()
	info, err = file.Stat()
	if err != nil {
		return nil, false, err
	}
	if !info.Mode().IsRegular() {
		return nil, false, errors.New("not a regular file")
	}
	data, err := io.ReadAll(io.LimitReader(file, int64(limit)+1))
	if err != nil {
		return nil, false, err
	}
	if len(data) > limit {
		return nil, false, fmt.Errorf("exceeds %d bytes", limit)
	}
	if !utf8.Valid(data) {
		return nil, false, errors.New("not valid UTF-8")
	}
	return data, true, nil
}

func parseMetadata(data []byte) (metadata, error) {
	key := sha256.Sum256(data)
	metadataCache.mu.Lock()
	cached, exists := metadataCache.entries[key]
	metadataCache.mu.Unlock()
	if exists {
		return cached, nil
	}

	line, rest, _ := bytes.Cut(bytes.TrimPrefix(data, []byte("\xef\xbb\xbf")), []byte("\n"))
	if !isFrontMatterDelimiter(line) {
		return metadata{}, errors.New("missing YAML front matter")
	}
	for remaining := rest; len(remaining) != 0; {
		offset := len(rest) - len(remaining)
		line, remaining, _ = bytes.Cut(remaining, []byte("\n"))
		if !isFrontMatterDelimiter(line) {
			continue
		}
		var document struct {
			Name        yaml.Node `yaml:"name"`
			Description yaml.Node `yaml:"description"`
		}
		decoder := yaml.NewDecoder(bytes.NewReader(rest[:offset]))
		if err := decoder.Decode(&document); err != nil {
			return metadata{}, errors.New("invalid YAML front matter")
		}
		var extra yaml.Node
		switch err := decoder.Decode(&extra); {
		case err == nil:
			return metadata{}, errors.New("YAML front matter must contain exactly one document")
		case !errors.Is(err, io.EOF):
			return metadata{}, errors.New("invalid YAML front matter")
		}
		parsed := metadata{name: strings.TrimSpace(document.Name.Value), description: strings.TrimSpace(document.Description.Value)}
		if document.Name.Tag != "!!str" || document.Description.Tag != "!!str" || parsed.name == "" || parsed.description == "" {
			return metadata{}, errors.New("front matter requires non-blank name and description strings")
		}
		if !ValidName(parsed.name) {
			return metadata{}, errors.New("front matter name must be 1-128 Unicode code points without surrounding whitespace or control characters")
		}
		metadataCache.mu.Lock()
		if metadataCache.entries == nil || len(metadataCache.entries) >= 2*maxSkills {
			metadataCache.entries = make(map[[sha256.Size]byte]metadata)
		}
		metadataCache.entries[key] = parsed
		metadataCache.mu.Unlock()
		return parsed, nil
	}
	return metadata{}, errors.New("unterminated YAML front matter")
}

func isFrontMatterDelimiter(line []byte) bool {
	return bytes.Equal(bytes.TrimRight(line, " \t\r"), []byte("---"))
}
