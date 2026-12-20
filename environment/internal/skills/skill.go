package skills

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/skillset"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

var (
	errSkillUnsafe  = errors.New("unsafe skill entry")
	errSkillLimit   = errors.New("skill limit exceeded")
	errSkillChanged = errors.New("skill changed during verification")
)

func validateSkillName(name string) error {
	if !skillset.ValidName(name) {
		return errors.New("skill name is invalid")
	}
	return nil
}

func validatePattern(pattern string) error {
	if !utf8.ValidString(pattern) || pattern == "" || strings.TrimSpace(pattern) != pattern {
		return fail("INVALID_REQUEST", 400, "patterns must be non-blank trimmed UTF-8 strings")
	}
	if utf8.RuneCountInString(pattern) > maxNameRunes {
		return fail("INVALID_REQUEST", 400, "pattern is too long")
	}
	for _, r := range pattern {
		if unicode.IsControl(r) {
			return fail("INVALID_REQUEST", 400, "pattern contains a control character")
		}
	}
	return nil
}

// matchPattern supports only the documented '*' and '?' wildcards.
func matchPattern(pattern, value string) bool {
	p, s := []rune(pattern), []rune(value)
	pi, si := 0, 0
	star, matched := -1, 0
	for si < len(s) {
		if pi < len(p) && (p[pi] == '?' || p[pi] == s[si]) {
			pi++
			si++
			continue
		}
		if pi < len(p) && p[pi] == '*' {
			star = pi
			matched = si
			pi++
			continue
		}
		if star != -1 {
			pi = star + 1
			matched++
			si = matched
			continue
		}
		return false
	}
	for pi < len(p) && p[pi] == '*' {
		pi++
	}
	return pi == len(p)
}

func validCommit(commit string) bool {
	if len(commit) != 40 {
		return false
	}
	for i := 0; i < len(commit); i++ {
		c := commit[i]
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

func validContentHash(hash string) bool {
	if len(hash) != len("sha256:")+64 || !strings.HasPrefix(hash, "sha256:") {
		return false
	}
	for i := len("sha256:"); i < len(hash); i++ {
		c := hash[i]
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

func validateDirectoryName(name string) error {
	if name == "" || len(name) > 64 {
		return errors.New("invalid skill directory name")
	}
	for i := 0; i < len(name); i++ {
		c := name[i]
		if i == 0 && !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9') {
			return errors.New("invalid skill directory name")
		}
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
			return errors.New("invalid skill directory name")
		}
	}
	if name[len(name)-1] == '-' || windowsReservedName(name) {
		return errors.New("invalid skill directory name")
	}
	return nil
}

func newSkillDirectoryName() string {
	return "s-" + strings.ReplaceAll(uuid.New(), "-", "")
}

func validateComponent(name string) error {
	if name == "" || name == "." || name == ".." || name == ".git" {
		return errSkillUnsafe
	}
	if len(name) > maxComponentBytes || !utf8.ValidString(name) {
		return errSkillUnsafe
	}
	if strings.HasSuffix(name, " ") || strings.HasSuffix(name, ".") {
		return errSkillUnsafe
	}
	if windowsReservedName(name) {
		return errSkillUnsafe
	}
	for _, r := range name {
		if unicode.IsControl(r) || r == '/' || r == '\\' || strings.ContainsRune(`<>:"|?*`, r) {
			return errSkillUnsafe
		}
	}
	return nil
}

func windowsReservedName(name string) bool {
	base := name
	if index := strings.IndexByte(base, '.'); index >= 0 {
		base = base[:index]
	}
	base = strings.ToUpper(base)
	switch base {
	case "CON", "PRN", "AUX", "NUL":
		return true
	}
	if len(base) == 4 && (strings.HasPrefix(base, "COM") || strings.HasPrefix(base, "LPT")) &&
		base[3] >= '1' && base[3] <= '9' {
		return true
	}
	return false
}

func validateSourcePath(path string) error {
	if path == "." {
		return nil
	}
	if path == "" || strings.HasPrefix(path, "/") || strings.HasSuffix(path, "/") || len(path) > maxPathBytes {
		return errSkillUnsafe
	}
	for _, component := range strings.Split(path, "/") {
		if err := validateComponent(component); err != nil {
			return err
		}
	}
	return nil
}

// parseSkillMetadata delegates front matter parsing to the shared skillset package.
func parseSkillMetadata(data []byte) (name, description string, err error) {
	file, err := skillset.Parse(data)
	if err != nil {
		return "", "", err
	}
	if !skillset.ValidName(file.Name) {
		return "", "", errors.New("skill name is invalid")
	}
	if strings.TrimSpace(file.Description) == "" {
		return "", "", errors.New("skill description is blank")
	}
	return file.Name, file.Description, nil
}

func ignoredForHash(name string) bool {
	switch name {
	case ".git", ".DS_Store", "Thumbs.db":
		return true
	}
	return false
}

type hashFile struct {
	rel  string
	exec bool
	size int64
}

// hashDirectoryPath computes the stable skill content digest: relative path,
// executable bit and file bytes in sorted order.
func hashDirectoryPath(dirPath string) (string, int64, error) {
	info, err := os.Lstat(dirPath)
	if err != nil {
		return "", 0, err
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return "", 0, errSkillUnsafe
	}
	root, err := os.OpenRoot(dirPath)
	if err != nil {
		return "", 0, err
	}
	defer root.Close()

	var files []hashFile
	var total int64
	var walk func(rel string, depth int) error
	walk = func(rel string, depth int) error {
		dirName := rel
		if dirName == "" {
			dirName = "."
		}
		dir, err := root.Open(dirName)
		if err != nil {
			return err
		}
		entries, err := dir.ReadDir(maxSourceFiles + 1)
		closeErr := dir.Close()
		if err != nil && !errors.Is(err, io.EOF) {
			return err
		}
		if closeErr != nil {
			return closeErr
		}
		if len(entries) > maxSourceFiles {
			return errSkillLimit
		}
		slices.SortFunc(entries, func(a, b os.DirEntry) int { return strings.Compare(a.Name(), b.Name()) })
		seen := make(map[string]string, len(entries))
		for _, entry := range entries {
			name := entry.Name()
			if ignoredForHash(name) {
				continue
			}
			if err := validateComponent(name); err != nil {
				return err
			}
			folded := strings.ToLower(name)
			if previous, duplicate := seen[folded]; duplicate && previous != name {
				return errSkillUnsafe
			}
			seen[folded] = name
			relPath := name
			if rel != "" {
				relPath = rel + "/" + name
			}
			if len(relPath) > maxPathBytes {
				return errSkillUnsafe
			}
			info, err := root.Lstat(relPath)
			if err != nil {
				return err
			}
			if info.Mode()&os.ModeSymlink != 0 {
				return errSkillUnsafe
			}
			if info.IsDir() {
				if depth+1 > maxSourceDepth {
					return errSkillLimit
				}
				if err := walk(relPath, depth+1); err != nil {
					return err
				}
				continue
			}
			if !info.Mode().IsRegular() {
				return errSkillUnsafe
			}
			if info.Size() > maxSkillBytes || total+info.Size() > maxSkillBytes {
				return errSkillLimit
			}
			if len(files) >= maxSourceFiles {
				return errSkillLimit
			}
			total += info.Size()
			files = append(files, hashFile{rel: relPath, exec: info.Mode().Perm()&0o111 != 0, size: info.Size()})
		}
		return nil
	}
	if err := walk("", 0); err != nil {
		return "", 0, err
	}
	slices.SortFunc(files, func(a, b hashFile) int { return strings.Compare(a.rel, b.rel) })

	hasher := sha256.New()
	_, _ = io.WriteString(hasher, "kk-skill-digest-v1\n")
	for _, file := range files {
		mode := "-"
		if file.exec {
			mode = "x"
		}
		if _, err := fmt.Fprintf(hasher, "%s\x00%s\x00%d\x00", file.rel, mode, file.size); err != nil {
			return "", 0, err
		}
		handle, err := root.OpenFile(file.rel, os.O_RDONLY, 0)
		if err != nil {
			return "", 0, err
		}
		info, err := handle.Stat()
		if err != nil {
			_ = handle.Close()
			return "", 0, err
		}
		if !info.Mode().IsRegular() || info.Size() != file.size ||
			(info.Mode().Perm()&0o111 != 0) != file.exec {
			_ = handle.Close()
			return "", 0, errSkillChanged
		}
		written, copyErr := io.CopyN(hasher, handle, file.size)
		if copyErr != nil || written != file.size {
			_ = handle.Close()
			return "", 0, errSkillChanged
		}
		var extra [1]byte
		read, readErr := handle.Read(extra[:])
		closeErr := handle.Close()
		if read != 0 || (readErr != nil && !errors.Is(readErr, io.EOF)) || closeErr != nil {
			return "", 0, errSkillChanged
		}
		_, _ = hasher.Write([]byte{0})
	}
	return "sha256:" + hex.EncodeToString(hasher.Sum(nil)), total, nil
}
