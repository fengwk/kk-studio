package coding

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf16"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/skillset"
)

const (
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
	Skills []agentSkill `json:"skills"`
	Rules  []agentRule  `json:"rules"`
}

type agentContextArguments struct {
	cwd         string
	globalRules []string
	skillsOnly  bool
}

// Parsed metadata is cached by content digest inside skillset; the filesystem is
// traversed and files are read on every call, so replacements, additions,
// deletions and same-mtime edits are visible.
func agentContext(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	args, err := decodeAgentContextArguments(call.Arguments)
	if err != nil {
		return toCapabilityErrorResult(call.InvocationID, err), nil
	}
	result, err := readAgentContext(ctx, args)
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

func decodeAgentContextArguments(wire json.RawMessage) (agentContextArguments, error) {
	var parsed agentContextArguments
	args, valid := decodeUniqueObject(wire)
	if !valid {
		return parsed, rejectInput("invalid agent.context arguments")
	}
	for key := range args {
		switch key {
		case "cwd", "builtinAgentsMdPaths", "skillsOnly":
		default:
			return parsed, rejectInput("unknown agent.context argument")
		}
	}
	if json.Unmarshal(args["cwd"], &parsed.cwd) != nil || !filepath.IsAbs(parsed.cwd) || strings.ContainsRune(parsed.cwd, 0) {
		return parsed, rejectInput("cwd must be an absolute path")
	}
	parsed.cwd = filepath.Clean(parsed.cwd)
	if json.Unmarshal(args["builtinAgentsMdPaths"], &parsed.globalRules) != nil || parsed.globalRules == nil || len(parsed.globalRules) > maxAgentRulePaths {
		return parsed, rejectInput(fmt.Sprintf("builtinAgentsMdPaths must be an array of at most %d paths", maxAgentRulePaths))
	}
	seenRules := make(map[string]struct{}, len(parsed.globalRules))
	for _, path := range parsed.globalRules {
		if !validAgentRulePath(path) {
			return parsed, rejectInput(fmt.Sprintf("builtinAgentsMdPaths entries must be non-blank paths of at most %d UTF-16 code units without control characters and be absolute or home-relative", maxAgentRulePathUTF16))
		}
		if _, duplicate := seenRules[path]; duplicate {
			return parsed, rejectInput("builtinAgentsMdPaths entries must not contain duplicates")
		}
		seenRules[path] = struct{}{}
	}
	var ok bool
	if raw, present := args["skillsOnly"]; present {
		if parsed.skillsOnly, ok = decodeBoolean(raw); !ok {
			return parsed, rejectInput("skillsOnly must be a boolean")
		}
	}
	return parsed, nil
}

// decodeBoolean rejects an absent or null value, which json.Unmarshal would read as false.
func decodeBoolean(raw json.RawMessage) (value, ok bool) {
	var decoded any
	if json.Unmarshal(raw, &decoded) != nil {
		return false, false
	}
	value, ok = decoded.(bool)
	return value, ok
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

func readAgentContext(ctx context.Context, args agentContextArguments) (agentContextResult, error) {
	result := agentContextResult{Skills: []agentSkill{}, Rules: []agentRule{}}
	if err := ctx.Err(); err != nil {
		return result, err
	}
	var home string
	if !args.skillsOnly {
		var err error
		home, err = os.UserHomeDir()
		if err != nil || !filepath.IsAbs(home) {
			return result, errors.New("daemon user home directory is unavailable or not absolute")
		}
	}
	project, err := os.OpenRoot(args.cwd)
	if err != nil {
		return result, fmt.Errorf("open project directory: %w", err)
	}
	defer project.Close()

	files, err := scanProjectSkills(ctx, project)
	if err != nil {
		return result, err
	}
	for _, file := range files {
		result.Skills = append(result.Skills, agentSkill{Name: file.Name, Description: file.Description, Path: file.Location})
	}
	if args.skillsOnly {
		return result, nil
	}

	rulePaths := make([]string, 0, len(args.globalRules)+1)
	for _, path := range args.globalRules {
		resolved, err := resolveAgentRulePath(home, path)
		if err != nil {
			return result, fmt.Errorf("resolve rule file %q: %w", path, err)
		}
		rulePaths = append(rulePaths, resolved)
	}
	rulePaths = append(rulePaths, filepath.Join(args.cwd, "AGENTS.md"))
	seenRulePaths := make(map[string]struct{}, len(rulePaths))
	for _, path := range rulePaths {
		if _, duplicate := seenRulePaths[path]; duplicate {
			continue
		}
		seenRulePaths[path] = struct{}{}
		if err := ctx.Err(); err != nil {
			return result, err
		}
		data, present, err := skillset.ReadFile(nil, path, maxAgentRuleBytes, true)
		if err != nil {
			return result, fmt.Errorf("read rule file %q: %w", path, err)
		}
		if present {
			result.Rules = append(result.Rules, agentRule{Path: path, Content: string(data)})
		}
	}
	return result, nil
}

// Open each directory under its own root so a symlink cannot escape its parent.
func scanProjectSkills(ctx context.Context, project *os.Root) ([]skillset.File, error) {
	agents, err := openAgentDirectory(project, ".agents")
	if err != nil || agents == nil {
		return nil, err
	}
	defer agents.Close()
	skills, err := openAgentDirectory(agents, "skills")
	if err != nil || skills == nil {
		return nil, err
	}
	defer skills.Close()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	files, err := skillset.ScanRoot(skills)
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return files, nil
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
