package coding

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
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
	"unicode/utf16"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/runtime"
	"go.yaml.in/yaml/v3"
)

const (
	maxAgentSkills        = 128 // per root, and per selection
	maxAgentSkillEntries  = 512 // directory entries visited per root
	maxAgentSkillBytes    = 64 << 10
	maxAgentRuleBytes     = 32 << 10
	maxAgentRulePaths     = 16
	maxAgentRulePathUTF16 = 4096
	maxAgentContextBytes  = 1 << 20 // runtime details JSON limit
)

type agentSkill struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Path        string `json:"path"`
}

type agentRule struct {
	Path    string `json:"path"`
	Content string `json:"content"`
}

type agentContextResult struct {
	Skills            []agentSkill `json:"skills"`
	Rules             []agentRule  `json:"rules"`
	MissingSkillNames []string     `json:"missingSkillNames"`
}

// Only parsed metadata is cached. The filesystem is traversed and files are read
// on every call, so replacements, additions, deletions and same-mtime edits are visible.
type agentContextReader struct {
	mu    sync.Mutex
	cache map[[sha256.Size]byte]agentSkill
}

func (r *agentContextReader) execute(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	cwd, globalRules, names, err := decodeAgentContextArguments(call.Arguments)
	if err != nil {
		return toCapabilityErrorResult(call.InvocationID, err), nil
	}
	result, err := r.read(ctx, cwd, globalRules, names)
	if err != nil {
		if ctx.Err() != nil {
			return toCapabilityErrorResult(call.InvocationID, ctx.Err()), nil
		}
		return codedErrorResult(call.InvocationID, "FAILED", err.Error()), nil
	}
	details := mustJSON(result)
	if len(details) > maxAgentContextBytes || call.MaxOutputBytes > 0 && int64(len(details)) > call.MaxOutputBytes {
		return codedErrorResult(call.InvocationID, "FAILED", "agent context exceeds the result size limit"), nil
	}
	return runtime.CapabilityResult{CallID: call.InvocationID, Details: details}, nil
}

func decodeAgentContextArguments(wire json.RawMessage) (cwd string, globalRules, names []string, err error) {
	var args map[string]json.RawMessage
	if json.Unmarshal(wire, &args) != nil || args == nil {
		return "", nil, nil, rejectInput("invalid agent.context arguments")
	}
	for key := range args {
		if key != "cwd" && key != "skillNames" && key != "builtinAgentsMdPaths" {
			return "", nil, nil, rejectInput("unknown agent.context argument")
		}
	}
	if json.Unmarshal(args["cwd"], &cwd) != nil || !filepath.IsAbs(cwd) || strings.ContainsRune(cwd, 0) {
		return "", nil, nil, rejectInput("cwd must be an absolute path")
	}
	rawRules, present := args["builtinAgentsMdPaths"]
	if !present || json.Unmarshal(rawRules, &globalRules) != nil || globalRules == nil || len(globalRules) > maxAgentRulePaths {
		return "", nil, nil, rejectInput(fmt.Sprintf("builtinAgentsMdPaths must be an array of at most %d paths", maxAgentRulePaths))
	}
	seenRules := make(map[string]struct{}, len(globalRules))
	for _, path := range globalRules {
		if !validAgentRulePath(path) {
			return "", nil, nil, rejectInput(fmt.Sprintf("builtinAgentsMdPaths entries must be non-blank paths of at most %d UTF-16 code units without control characters and be absolute or home-relative", maxAgentRulePathUTF16))
		}
		if _, duplicate := seenRules[path]; duplicate {
			return "", nil, nil, rejectInput("builtinAgentsMdPaths entries must not contain duplicates")
		}
		seenRules[path] = struct{}{}
	}
	if json.Unmarshal(args["skillNames"], &names) != nil || names == nil || len(names) > maxAgentSkills {
		return "", nil, nil, rejectInput(fmt.Sprintf("skillNames must be an array of at most %d names", maxAgentSkills))
	}
	for _, name := range names {
		if strings.TrimSpace(name) == "" {
			return "", nil, nil, rejectInput("skill names must be non-blank strings")
		}
	}
	return filepath.Clean(cwd), globalRules, names, nil
}

func validAgentRulePath(path string) bool {
	if strings.TrimSpace(path) == "" || len(utf16.Encode([]rune(path))) > maxAgentRulePathUTF16 {
		return false
	}
	for _, r := range path {
		if unicode.IsControl(r) {
			return false
		}
	}
	if isAgentHomePath(path) {
		return true
	}
	return filepath.IsAbs(path) || strings.HasPrefix(path, "/") || isAbsoluteWindowsAgentPath(path)
}

func isAbsoluteWindowsAgentPath(path string) bool {
	if len(path) >= 3 && ((path[0] >= 'a' && path[0] <= 'z') || (path[0] >= 'A' && path[0] <= 'Z')) && path[1] == ':' && (path[2] == '/' || path[2] == '\\') {
		return true
	}
	if strings.HasPrefix(path, `\\`) {
		parts := strings.Split(path[2:], `\`)
		return len(parts) >= 2 && parts[0] != "" && parts[1] != ""
	}
	return false
}

func isAgentHomePath(path string) bool {
	if path == "$HOME" || path == "${HOME}" {
		return true
	}
	_, ok := config.HomePathSuffix(path)
	return ok
}

func resolveAgentRulePath(home, path string) (string, error) {
	if suffix, ok := config.HomePathSuffix(path); ok {
		suffix = strings.ReplaceAll(suffix, `\`, string(filepath.Separator))
		path = filepath.Join(home, suffix)
	} else if path == "$HOME" || path == "${HOME}" {
		path = home
	}
	if !filepath.IsAbs(path) {
		return "", errors.New("path is not absolute on the daemon host")
	}
	return filepath.Clean(path), nil
}

func (r *agentContextReader) read(ctx context.Context, cwd string, globalRules, names []string) (agentContextResult, error) {
	result := agentContextResult{
		Skills:            []agentSkill{},
		Rules:             []agentRule{},
		MissingSkillNames: []string{},
	}
	if err := ctx.Err(); err != nil {
		return result, err
	}
	home, err := os.UserHomeDir()
	if err != nil || !filepath.IsAbs(home) {
		return result, errors.New("daemon user home directory is unavailable or not absolute")
	}
	project, err := os.OpenRoot(cwd)
	if err != nil {
		return result, fmt.Errorf("open project directory: %w", err)
	}
	defer project.Close()

	if len(names) != 0 {
		user, err := os.OpenRoot(home)
		if err != nil {
			return result, fmt.Errorf("open daemon user home: %w", err)
		}
		defer user.Close()
		skills, err := r.scanSkills(ctx, user)
		if err != nil {
			return result, err
		}
		local, err := r.scanSkills(ctx, project)
		if err != nil {
			return result, err
		}
		for _, name := range names {
			if skill, ok := local[name]; ok {
				result.Skills = append(result.Skills, skill)
			} else if skill, ok := skills[name]; ok {
				result.Skills = append(result.Skills, skill)
			} else {
				result.MissingSkillNames = append(result.MissingSkillNames, name)
			}
		}
	}

	rulePaths := make([]string, 0, len(globalRules)+1)
	for _, path := range globalRules {
		resolved, err := resolveAgentRulePath(home, path)
		if err != nil {
			return result, fmt.Errorf("resolve rule file %q: %w", path, err)
		}
		rulePaths = append(rulePaths, resolved)
	}
	rulePaths = append(rulePaths, filepath.Join(cwd, "AGENTS.md"))
	seenRulePaths := make(map[string]struct{}, len(rulePaths))
	for _, path := range rulePaths {
		if _, duplicate := seenRulePaths[path]; duplicate {
			continue
		}
		seenRulePaths[path] = struct{}{}
		if err := ctx.Err(); err != nil {
			return result, err
		}
		data, present, err := readAgentFile(nil, path, maxAgentRuleBytes, true)
		if err != nil {
			return result, fmt.Errorf("read rule file %q: %w", path, err)
		}
		if present {
			result.Rules = append(result.Rules, agentRule{Path: path, Content: string(data)})
		}
	}
	return result, nil
}

func (r *agentContextReader) scanSkills(ctx context.Context, owner *os.Root) (map[string]agentSkill, error) {
	agents, err := openAgentDirectory(owner, ".agents")
	if err != nil || agents == nil {
		return nil, err
	}
	defer agents.Close()
	root, err := openAgentDirectory(agents, "skills")
	if err != nil || root == nil {
		return nil, err
	}
	defer root.Close()
	rootPath := root.Name()
	dir, err := root.Open(".")
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	entries, err := dir.ReadDir(maxAgentSkillEntries + 1)
	if err != nil && !errors.Is(err, io.EOF) {
		return nil, err
	}
	if len(entries) > maxAgentSkillEntries {
		return nil, fmt.Errorf("skill root %q exceeds %d directory entries", rootPath, maxAgentSkillEntries)
	}
	slices.SortFunc(entries, func(a, b os.DirEntry) int { return strings.Compare(a.Name(), b.Name()) })
	skills := make(map[string]agentSkill)
	for _, entry := range entries {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		isDir := entry.IsDir()
		if entry.Type()&os.ModeSymlink != 0 {
			info, err := root.Stat(entry.Name())
			if err != nil {
				logSkillDiagnostic(ctx, "resolve", filepath.Join(rootPath, entry.Name()), err)
				continue
			}
			isDir = info.IsDir()
		}
		if !isDir {
			continue
		}
		relativeFile := filepath.Join(entry.Name(), "SKILL.md")
		path := filepath.Join(rootPath, relativeFile)
		data, present, err := readAgentFile(root, relativeFile, maxAgentSkillBytes, true)
		if err != nil {
			logSkillDiagnostic(ctx, "read", path, err)
			continue
		}
		if !present {
			continue
		}
		skill, err := r.skillMetadata(data)
		if err != nil {
			logSkillDiagnostic(ctx, "parse", path, err)
			continue
		}
		if _, duplicate := skills[skill.Name]; duplicate {
			logSkillDiagnostic(ctx, "duplicate", path, fmt.Errorf("duplicate skill name %q in skill root %q", skill.Name, rootPath))
			continue
		}
		if len(skills) == maxAgentSkills {
			return nil, fmt.Errorf("skill root %q exceeds %d skills", rootPath, maxAgentSkills)
		}
		skill.Path = path
		skills[skill.Name] = skill
	}
	return skills, nil
}

func logSkillDiagnostic(ctx context.Context, operation, path string, err error) {
	slog.WarnContext(ctx, "agent skill entry ignored", "operation", operation, "path", path, "error", err)
}

// An absent directory contributes no skills; a dangling or escaping link is an error.
func openAgentDirectory(parent *os.Root, name string) (*os.Root, error) {
	root, err := parent.OpenRoot(name)
	if errors.Is(err, os.ErrNotExist) {
		if _, linkErr := parent.Lstat(name); errors.Is(linkErr, os.ErrNotExist) {
			return nil, nil
		}
	}
	if err != nil {
		return nil, fmt.Errorf("open skill directory %q: %w", filepath.Join(parent.Name(), name), err)
	}
	return root, nil
}

func readAgentFile(root *os.Root, path string, limit int, optional bool) ([]byte, bool, error) {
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
	file, err := open(path, agentReadFlags, 0)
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

func (r *agentContextReader) skillMetadata(data []byte) (agentSkill, error) {
	key := sha256.Sum256(data)
	r.mu.Lock()
	cached, exists := r.cache[key]
	r.mu.Unlock()
	if exists {
		return cached, nil
	}

	line, rest, _ := bytes.Cut(bytes.TrimPrefix(data, []byte("\xef\xbb\xbf")), []byte("\n"))
	if !isFrontMatterDelimiter(line) {
		return agentSkill{}, errors.New("missing YAML front matter")
	}
	for remaining := rest; len(remaining) != 0; {
		offset := len(rest) - len(remaining)
		line, remaining, _ = bytes.Cut(remaining, []byte("\n"))
		if !isFrontMatterDelimiter(line) {
			continue
		}
		var metadata struct {
			Name        yaml.Node `yaml:"name"`
			Description yaml.Node `yaml:"description"`
		}
		decoder := yaml.NewDecoder(bytes.NewReader(rest[:offset]))
		if err := decoder.Decode(&metadata); err != nil {
			return agentSkill{}, errors.New("invalid YAML front matter")
		}
		var extra yaml.Node
		switch err := decoder.Decode(&extra); {
		case err == nil:
			return agentSkill{}, errors.New("YAML front matter must contain exactly one document")
		case !errors.Is(err, io.EOF):
			return agentSkill{}, errors.New("invalid YAML front matter")
		}
		skill := agentSkill{Name: strings.TrimSpace(metadata.Name.Value), Description: strings.TrimSpace(metadata.Description.Value)}
		if metadata.Name.Tag != "!!str" || metadata.Description.Tag != "!!str" || skill.Name == "" || skill.Description == "" {
			return agentSkill{}, errors.New("front matter requires non-blank name and description strings")
		}
		r.mu.Lock()
		if r.cache == nil || len(r.cache) >= 2*maxAgentSkills {
			r.cache = make(map[[sha256.Size]byte]agentSkill)
		}
		r.cache[key] = skill
		r.mu.Unlock()
		return skill, nil
	}
	return agentSkill{}, errors.New("unterminated YAML front matter")
}

func isFrontMatterDelimiter(line []byte) bool {
	return bytes.Equal(bytes.TrimRight(line, " \t\r"), []byte("---"))
}
