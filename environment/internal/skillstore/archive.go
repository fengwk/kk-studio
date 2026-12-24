package skillstore

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

const (
	maxUnpackedBytes  = 16 << 20
	maxEntries        = 512
	maxPathBytes      = 1024
	maxComponentBytes = 255
	executableComment = "x"
)

// inspect verifies the archive bytes and its complete entry list before anything is written.
func inspect(pkg *protocol.SkillPackage, archive []byte) ([]*zip.File, error) {
	digest := sha256.Sum256(archive)
	if int64(len(archive)) != pkg.GetSize() || hex.EncodeToString(digest[:]) != pkg.GetSha256() {
		return nil, coded(CodeDigestMismatch, "skill package content does not match its digest")
	}
	reader, err := zip.NewReader(bytes.NewReader(archive), int64(len(archive)))
	if err != nil {
		return nil, &codedError{CodeInvalidPackage, err}
	}
	if len(reader.File) > maxEntries {
		return nil, coded(CodePackageTooLarge, "skill package has too many entries")
	}
	var total uint64
	// Lowercase path -> spelling and kind, for files and all their parent directories.
	seen := make(map[string]node)
	for _, file := range reader.File {
		if !file.Mode().IsRegular() || !validPath(file.Name) || (file.Comment != "" && file.Comment != executableComment) {
			return nil, coded(CodeInvalidPackage, "skill package contains an unsupported entry")
		}
		if strings.EqualFold(file.Name, recordName) {
			return nil, coded(CodeInvalidPackage, "skill package contains a reserved file")
		}
		if file.UncompressedSize64 > maxUnpackedBytes-total {
			return nil, coded(CodePackageTooLarge, "skill package unpacks to too many bytes")
		}
		total += file.UncompressedSize64
		for name, kind := file.Name, isFile; name != "."; name, kind = path.Dir(name), isDirectory {
			key := strings.ToLower(name)
			current := node{name, kind}
			previous, exists := seen[key]
			if exists && (previous != current || kind == isFile) {
				return nil, coded(CodeInvalidPackage, "skill package entries conflict")
			}
			seen[key] = current
		}
	}
	if seen["skill.md"] != (node{"SKILL.md", isFile}) {
		return nil, coded(CodeInvalidSkill, "skill package has no SKILL.md")
	}
	return reader.File, nil
}

type nodeKind bool

const (
	isFile      nodeKind = false
	isDirectory nodeKind = true
)

type node struct {
	name string
	kind nodeKind
}

func extract(ctx context.Context, root *os.Root, stage string, files []*zip.File) error {
	for _, file := range files {
		if err := ctx.Err(); err != nil {
			return err
		}
		target := filepath.Join(stage, filepath.FromSlash(file.Name))
		if err := root.MkdirAll(filepath.Dir(target), 0o700); err != nil {
			return err
		}
		content, err := file.Open()
		if err != nil {
			return &codedError{CodeInvalidPackage, err}
		}
		mode := os.FileMode(0o600)
		if file.Comment == executableComment {
			mode = 0o700
		}
		// The declared sizes were added up by inspect; never write beyond them.
		source := &entryReader{reader: io.LimitReader(content, int64(file.UncompressedSize64)+1)}
		err = writeFile(root, target, mode, source)
		if closeErr := content.Close(); source.err == nil {
			source.err = closeErr
		}
		if source.err != nil || uint64(source.read) != file.UncompressedSize64 && err == nil {
			return &codedError{CodeInvalidPackage, errors.Join(errors.New("skill package entry is corrupt"), source.err)}
		}
		if err != nil {
			return err
		}
	}
	return nil
}

// entryReader keeps archive errors apart from file system errors.
type entryReader struct {
	reader io.Reader
	read   int64
	err    error
}

func (r *entryReader) Read(p []byte) (int, error) {
	n, err := r.reader.Read(p)
	r.read += int64(n)
	if err != nil && err != io.EOF {
		r.err = err
	}
	return n, err
}

// validPath accepts only slash-separated relative paths that every supported platform can store.
func validPath(name string) bool {
	if name == "" || len(name) > maxPathBytes || !utf8.ValidString(name) {
		return false
	}
	for _, component := range strings.Split(name, "/") {
		if component == "" || len(component) > maxComponentBytes ||
			strings.HasSuffix(component, ".") || strings.HasSuffix(component, " ") || // also "." and ".."
			strings.ContainsAny(component, `\<>:"|?*`) || strings.ContainsFunc(component, unicode.IsControl) ||
			reservedOnWindows(component) {
			return false
		}
	}
	return true
}

func reservedOnWindows(component string) bool {
	base, _, _ := strings.Cut(strings.ToUpper(component), ".")
	switch base {
	case "CON", "PRN", "AUX", "NUL":
		return true
	}
	return len(base) == 4 && (strings.HasPrefix(base, "COM") || strings.HasPrefix(base, "LPT")) && base[3] >= '1' && base[3] <= '9'
}

func sortEntries(entries []os.DirEntry) []os.DirEntry {
	slices.SortFunc(entries, func(a, b os.DirEntry) int { return strings.Compare(a.Name(), b.Name()) })
	return entries
}
