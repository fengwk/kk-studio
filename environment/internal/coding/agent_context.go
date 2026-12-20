package coding

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/skillset"
)

const (
	maxAgentSkills        = 128 // per selection; skillset enforces the same root limit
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

// Parsed metadata is cached by content digest inside skillset; the filesystem is
// traversed and files are read on every call, so replacements, additions,
// deletions and same-mtime edits are visible.
type agentContextReader struct{}

func (r *agentContextReader) execute(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	cwd, globalRules, names, skillsOnly, err := decodeAgentContextArguments(call.Arguments)
	if err != nil {
		return toCapabilityErrorResult(call.InvocationID, err), nil
	}
	result, err := r.read(ctx, capability.Config.DataDir, cwd, globalRules, names, skillsOnly)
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

func decodeAgentContextArguments(wire json.RawMessage) (cwd string, globalRules, names []string, skillsOnly bool, err error) {
	var args map[string]json.RawMessage
	if json.Unmarshal(wire, &args) != nil || args == nil {
		return "", nil, nil, false, rejectInput("invalid agent.context arguments")
	}
	for key := range args {
		if key != "cwd" && key != "skillNames" && key != "builtinAgentsMdPaths" && key != "skillsOnly" {
			return "", nil, nil, false, rejectInput("unknown agent.context argument")
		}
	}
	if json.Unmarshal(args["cwd"], &cwd) != nil || !filepath.IsAbs(cwd) || strings.ContainsRune(cwd, 0) {
		return "", nil, nil, false, rejectInput("cwd must be an absolute path")
	}
	rawRules, present := args["builtinAgentsMdPaths"]
	if !present || json.Unmarshal(rawRules, &globalRules) != nil || globalRules == nil || len(globalRules) > maxAgentRulePaths {
		return "", nil, nil, false, rejectInput(fmt.Sprintf("builtinAgentsMdPaths must be an array of at most %d paths", maxAgentRulePaths))
	}
	seenRules := make(map[string]struct{}, len(globalRules))
	for _, path := range globalRules {
		if !validAgentRulePath(path) {
			return "", nil, nil, false, rejectInput(fmt.Sprintf("builtinAgentsMdPaths entries must be non-blank paths of at most %d UTF-16 code units without control characters and be absolute or home-relative", maxAgentRulePathUTF16))
		}
		if _, duplicate := seenRules[path]; duplicate {
			return "", nil, nil, false, rejectInput("builtinAgentsMdPaths entries must not contain duplicates")
		}
		seenRules[path] = struct{}{}
	}
	if json.Unmarshal(args["skillNames"], &names) != nil || names == nil || len(names) > maxAgentSkills {
		return "", nil, nil, false, rejectInput(fmt.Sprintf("skillNames must be an array of at most %d names", maxAgentSkills))
	}
	for _, name := range names {
		if strings.TrimSpace(name) == "" {
			return "", nil, nil, false, rejectInput("skill names must be non-blank strings")
		}
	}
	if rawSkillsOnly, present := args["skillsOnly"]; present {
		var value any
		if json.Unmarshal(rawSkillsOnly, &value) != nil {
			return "", nil, nil, false, rejectInput("skillsOnly must be a boolean")
		}
		parsed, ok := value.(bool)
		if !ok {
			return "", nil, nil, false, rejectInput("skillsOnly must be a boolean")
		}
		skillsOnly = parsed
	}
	return filepath.Clean(cwd), globalRules, names, skillsOnly, nil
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
	return strings.HasPrefix(path, "/") || isAbsoluteWindowsAgentPath(path)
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

func (r *agentContextReader) read(ctx context.Context, cardRoot, cwd string, globalRules, names []string, skillsOnly bool) (agentContextResult, error) {
	result := agentContextResult{
		Skills:            []agentSkill{},
		Rules:             []agentRule{},
		MissingSkillNames: []string{},
	}
	if err := ctx.Err(); err != nil {
		return result, err
	}
	var home string
	if !skillsOnly {
		var err error
		home, err = os.UserHomeDir()
		if err != nil || !filepath.IsAbs(home) {
			return result, errors.New("daemon user home directory is unavailable or not absolute")
		}
	}
	project, err := os.OpenRoot(cwd)
	if err != nil {
		return result, fmt.Errorf("open project directory: %w", err)
	}
	defer project.Close()

	if len(names) != 0 {
		projectSkills, err := scanSkillRoot(ctx, project, ".agents", "skills")
		if err != nil {
			return result, err
		}
		cardSkills, err := scanCardSkills(ctx, cardRoot)
		if err != nil {
			return result, err
		}
		for _, name := range names {
			if skill, ok := projectSkills[name]; ok {
				result.Skills = append(result.Skills, skill)
			} else if skill, ok := cardSkills[name]; ok {
				result.Skills = append(result.Skills, skill)
			} else {
				result.MissingSkillNames = append(result.MissingSkillNames, name)
			}
		}
	}
	if skillsOnly {
		return result, nil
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

// scanSkillRoot walks a skill directory below owner, treating an absent
// directory as empty. skillset.Scan owns per-entry parsing and limits.
func scanSkillRoot(ctx context.Context, owner *os.Root, path ...string) (map[string]agentSkill, error) {
	current := owner
	var opened []*os.Root
	defer func() {
		for index := len(opened) - 1; index >= 0; index-- {
			opened[index].Close()
		}
	}()
	for _, name := range path {
		next, err := openAgentDirectory(current, name)
		if err != nil || next == nil {
			return nil, err
		}
		opened = append(opened, next)
		current = next
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	files, err := skillset.Scan(current.Name())
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	skills := make(map[string]agentSkill, len(files))
	for _, file := range files {
		skills[file.Name] = agentSkill{Name: file.Name, Description: file.Description, Path: file.Location}
	}
	return skills, nil
}

// scanCardSkills reads <card-root>/skills from the bound Environment card.
func scanCardSkills(ctx context.Context, cardRoot string) (map[string]agentSkill, error) {
	if cardRoot == "" {
		return nil, nil
	}
	if !filepath.IsAbs(cardRoot) || strings.ContainsRune(cardRoot, 0) {
		return nil, errors.New("environment card root must be an absolute path")
	}
	card, err := os.OpenRoot(cardRoot)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("open environment card root: %w", err)
	}
	defer card.Close()
	return scanSkillRoot(ctx, card, "skills")
}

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
