package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/skills"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const skillsUsage = `Usage:
  kk-cli skills --env <uuid> list [--card-root <dir>]
  kk-cli skills --env <uuid> discover <repository> [--ref <ref>] [--skill <name>]... [--pattern <pattern>]... [--card-root <dir>]
  kk-cli skills --env <uuid> add <repository> [--ref <ref>] [--commit <commit>] [--skill <name>]... [--pattern <pattern>]... [--yes] [--card-root <dir>]
  kk-cli skills --env <uuid> check [--skill <name>]... [--card-root <dir>]
  kk-cli skills --env <uuid> update <name>|--all [--commit <commit>] [--expected <hash>] [--yes] [--card-root <dir>]
  kk-cli skills --env <uuid> remove <name>...|--all [--expected <hash>]... [--yes] [--card-root <dir>]`

type skillsOptions struct {
	env         string
	cardRoot    string
	ref         string
	commit      string
	skillNames  []string
	patterns    []string
	expected    []string
	all         bool
	yes         bool
	help        bool
	positionals []string
}

func runSkills(ctx context.Context, args []string, in io.Reader, out, errOut io.Writer) error {
	options, err := parseSkillsOptions(args)
	if err != nil {
		return err
	}
	if options.help || len(options.positionals) == 0 {
		_, err := fmt.Fprintln(errOut, skillsUsage)
		if options.help {
			return err
		}
		return errors.New("usage: " + skillsUsage)
	}
	if options.env == "" {
		return errors.New("skills requires --env <uuid>")
	}
	env := strings.ToLower(options.env)
	if !uuid.Canonical(env) {
		return errors.New("--env must be a canonical UUID")
	}
	cardRoot, err := resolveSkillsCardRoot(env, options.cardRoot)
	if err != nil {
		return err
	}
	action := options.positionals[0]
	operands := options.positionals[1:]
	switch action {
	case "list":
		if len(operands) != 0 {
			return errors.New("usage: " + skillsUsage)
		}
		return runSkillsAction(ctx, cardRoot, out, skills.Request{Action: "list"})
	case "discover":
		if len(operands) != 1 || operands[0] == "" {
			return errors.New("usage: " + skillsUsage)
		}
		return runSkillsAction(ctx, cardRoot, out, skills.Request{
			Action: "discover", Repository: operands[0], Ref: options.ref,
			Names: options.skillNames, Patterns: options.patterns,
		})
	case "add":
		return runSkillsAdd(ctx, cardRoot, options, operands, in, out, errOut)
	case "check":
		names := append(append([]string(nil), operands...), options.skillNames...)
		return runSkillsAction(ctx, cardRoot, out, skills.Request{Action: "check", Names: names})
	case "update":
		return runSkillsUpdate(ctx, cardRoot, options, operands, in, out, errOut)
	case "remove":
		return runSkillsRemove(ctx, cardRoot, options, operands, in, out, errOut)
	default:
		return errors.New("unknown skills action; see kk-cli skills --help")
	}
}

func parseSkillsOptions(args []string) (skillsOptions, error) {
	var options skillsOptions
	valueFlags := map[string]func(string) error{
		"env":       func(value string) error { options.env = value; return nil },
		"card-root": func(value string) error { options.cardRoot = value; return nil },
		"ref":       func(value string) error { options.ref = value; return nil },
		"commit":    func(value string) error { options.commit = value; return nil },
		"skill":     func(value string) error { options.skillNames = append(options.skillNames, value); return nil },
		"pattern":   func(value string) error { options.patterns = append(options.patterns, value); return nil },
		"expected":  func(value string) error { options.expected = append(options.expected, value); return nil },
	}
	for index := 0; index < len(args); index++ {
		arg := args[index]
		if arg == "--" {
			options.positionals = append(options.positionals, args[index+1:]...)
			break
		}
		if !strings.HasPrefix(arg, "-") || arg == "-" {
			options.positionals = append(options.positionals, arg)
			continue
		}
		name, value, hasValue := strings.Cut(strings.TrimPrefix(arg, "-"), "=")
		if strings.HasPrefix(arg, "--") {
			name = strings.TrimPrefix(arg, "--")
			name, value, hasValue = strings.Cut(name, "=")
		}
		switch name {
		case "h", "help":
			options.help = true
			continue
		case "y", "yes":
			if hasValue {
				return skillsOptions{}, errors.New("usage: " + skillsUsage)
			}
			options.yes = true
			continue
		case "all":
			if hasValue {
				return skillsOptions{}, errors.New("usage: " + skillsUsage)
			}
			options.all = true
			continue
		}
		setter, ok := valueFlags[name]
		if !ok {
			return skillsOptions{}, errors.New("usage: " + skillsUsage)
		}
		if !hasValue {
			if index+1 >= len(args) {
				return skillsOptions{}, errors.New("usage: " + skillsUsage)
			}
			index++
			value = args[index]
		}
		if err := setter(value); err != nil {
			return skillsOptions{}, err
		}
	}
	return options, nil
}

func resolveSkillsCardRoot(env, root string) (string, error) {
	if root == "" {
		home, err := os.UserHomeDir()
		if err != nil || !filepath.IsAbs(home) {
			return "", errors.New("cannot locate the user home directory")
		}
		root = filepath.Join(home, ".kk-studio", "environments")
	}
	if !filepath.IsAbs(root) {
		return "", errors.New("--card-root must be an absolute path")
	}
	root = filepath.Clean(root)
	if filepath.Base(root) == env {
		return root, nil
	}
	if info, err := os.Lstat(root); err == nil && info.IsDir() {
		child := filepath.Join(root, env)
		if _, err := os.Lstat(child); err == nil {
			return child, nil
		}
		// Also accept a direct card directory even when its name is not the UUID.
		for _, marker := range []string{"skills.json", "skills", "daemon.json"} {
			if _, err := os.Lstat(filepath.Join(root, marker)); err == nil {
				return root, nil
			}
		}
	}
	return filepath.Join(root, env), nil
}

func executeSkills(ctx context.Context, cardRoot string, request skills.Request) (skills.Result, []byte, error) {
	data, err := json.Marshal(request)
	if err != nil {
		return skills.Result{}, nil, errors.New("could not encode skills request")
	}
	response, err := skills.Execute(ctx, cardRoot, data)
	if err != nil {
		return skills.Result{}, nil, err
	}
	var result skills.Result
	if err := json.Unmarshal(response, &result); err != nil {
		return skills.Result{}, nil, errors.New("invalid skills response")
	}
	return result, response, nil
}

func runSkillsAction(ctx context.Context, cardRoot string, out io.Writer, request skills.Request) error {
	_, response, err := executeSkills(ctx, cardRoot, request)
	if err != nil {
		return err
	}
	return printSkillsJSON(out, response)
}

func printSkillsJSON(w io.Writer, data []byte) error {
	_, err := fmt.Fprintln(w, string(data))
	return err
}

func confirmSkillsAction(in io.Reader, errOut io.Writer, preview []byte, auto bool) error {
	if len(preview) > 0 {
		if err := printSkillsJSON(errOut, preview); err != nil {
			return err
		}
	}
	if auto {
		return nil
	}
	if _, err := fmt.Fprint(errOut, "Confirm? [y/N]: "); err != nil {
		return err
	}
	reader := bufio.NewReader(in)
	line, err := reader.ReadString('\n')
	if err != nil && !errors.Is(err, io.EOF) {
		return errors.New("could not read confirmation")
	}
	answer := strings.ToLower(strings.TrimSpace(line))
	if answer != "y" && answer != "yes" {
		return errors.New("operation cancelled")
	}
	return nil
}

func runSkillsAdd(ctx context.Context, cardRoot string, options skillsOptions, operands []string, in io.Reader, out, errOut io.Writer) error {
	if len(operands) != 1 || operands[0] == "" {
		return errors.New("usage: " + skillsUsage)
	}
	if len(options.skillNames) == 0 && len(options.patterns) == 0 {
		return errors.New("add requires --skill or --pattern")
	}
	repository := operands[0]
	if options.commit != "" {
		return runSkillsAction(ctx, cardRoot, out, skills.Request{
			Action: "add", Repository: repository, Ref: options.ref, Commit: options.commit,
			Names: options.skillNames, Patterns: options.patterns,
		})
	}
	result, preview, err := executeSkills(ctx, cardRoot, skills.Request{
		Action: "discover", Repository: repository, Ref: options.ref,
		Names: options.skillNames, Patterns: options.patterns,
	})
	if err != nil {
		return err
	}
	if len(result.Items) == 0 {
		return errors.New("SKILL_NOT_FOUND: no skills matched the request")
	}
	ref, commit := result.Items[0].Ref, result.Items[0].Commit
	for _, item := range result.Items {
		if item.Ref != ref || item.Commit != commit {
			return errors.New("SOURCE_CHANGED: preview items do not share one source commit")
		}
	}
	if err := confirmSkillsAction(in, errOut, preview, options.yes); err != nil {
		return err
	}
	return runSkillsAction(ctx, cardRoot, out, skills.Request{
		Action: "add", Repository: repository, Ref: ref, Commit: commit,
		Names: options.skillNames, Patterns: options.patterns,
	})
}

func parseExpectedFlags(values []string, names []string) (map[string]string, bool, error) {
	expected := make(map[string]string)
	allExplicit := len(values) > 0
	for _, value := range values {
		if name, hash, ok := strings.Cut(value, "="); ok {
			if name == "" || hash == "" {
				return nil, false, errors.New("expected must be <name>=<contentHash> or <contentHash>")
			}
			if _, duplicate := expected[name]; duplicate {
				return nil, false, errors.New("duplicate expected name")
			}
			expected[name] = hash
			continue
		}
		if len(names) != 1 {
			return nil, false, errors.New("plain --expected requires exactly one skill name")
		}
		if _, duplicate := expected[names[0]]; duplicate {
			return nil, false, errors.New("duplicate expected name")
		}
		expected[names[0]] = value
	}
	if len(names) == 0 {
		return expected, allExplicit, nil
	}
	for _, name := range names {
		if expected[name] == "" {
			allExplicit = false
		}
	}
	return expected, allExplicit, nil
}

func runSkillsUpdate(ctx context.Context, cardRoot string, options skillsOptions, operands []string, in io.Reader, out, errOut io.Writer) error {
	names := append(append([]string(nil), operands...), options.skillNames...)
	if options.all && len(names) > 0 {
		return errors.New("update --all does not accept skill names")
	}
	if !options.all && len(names) != 1 {
		return errors.New("update requires one skill name or --all")
	}
	explicitExpected, allExplicit, err := parseExpectedFlags(options.expected, names)
	if err != nil {
		return err
	}
	if options.all {
		check, _, err := executeSkills(ctx, cardRoot, skills.Request{Action: "check"})
		if err != nil {
			return err
		}
		updates := make([]skills.Item, 0)
		for _, item := range check.Items {
			if item.Status == skills.StatusUpdate && item.TargetCommit != "" && item.ContentHash != "" {
				updates = append(updates, item)
			}
		}
		if len(updates) == 0 {
			return printSkillsJSON(out, []byte(`{"items":[]}`))
		}
		preview, err := json.Marshal(skills.Result{Items: updates})
		if err != nil {
			return errors.New("could not encode preview")
		}
		if err := confirmSkillsAction(in, errOut, preview, options.yes); err != nil {
			return err
		}
		combined := skills.Result{Items: []skills.Item{}}
		for _, item := range updates {
			updated, _, err := executeSkills(ctx, cardRoot, skills.Request{
				Action: "update", Names: []string{item.Name}, Commit: item.TargetCommit,
				Expected: map[string]string{item.Name: item.ContentHash},
			})
			if err != nil {
				return err
			}
			combined.Items = append(combined.Items, updated.Items...)
		}
		data, err := json.Marshal(combined)
		if err != nil {
			return errors.New("could not encode result")
		}
		return printSkillsJSON(out, data)
	}
	name := names[0]
	if options.commit != "" && allExplicit {
		return runSkillsAction(ctx, cardRoot, out, skills.Request{
			Action: "update", Ref: options.ref, Names: []string{name}, Commit: options.commit,
			Expected: map[string]string{name: explicitExpected[name]},
		})
	}
	check, _, err := executeSkills(ctx, cardRoot, skills.Request{Action: "check", Names: []string{name}})
	if err != nil {
		return err
	}
	var current skills.Item
	found := false
	for _, item := range check.Items {
		if item.Name == name {
			current = item
			found = true
			break
		}
	}
	if !found {
		return fmt.Errorf("SKILL_NOT_FOUND: managed skill %q was not found", name)
	}
	targetCommit := options.commit
	if targetCommit == "" {
		targetCommit = current.TargetCommit
	}
	expectedHash := explicitExpected[name]
	if expectedHash == "" {
		expectedHash = current.ContentHash
	}
	if targetCommit == "" || expectedHash == "" {
		return fmt.Errorf("skill %q is %s; no update target is available", name, current.Status)
	}
	previewItem := current
	previewItem.TargetCommit = targetCommit
	previewItem.ContentHash = expectedHash
	if previewItem.Status == skills.StatusCurrent || previewItem.Status == skills.StatusUpdate {
		previewItem.Status = skills.StatusUpdate
	}
	preview, err := json.Marshal(skills.Result{Items: []skills.Item{previewItem}})
	if err != nil {
		return errors.New("could not encode preview")
	}
	if err := confirmSkillsAction(in, errOut, preview, options.yes); err != nil {
		return err
	}
	return runSkillsAction(ctx, cardRoot, out, skills.Request{
		Action: "update", Ref: options.ref, Names: []string{name}, Commit: targetCommit,
		Expected: map[string]string{name: expectedHash},
	})
}

func runSkillsRemove(ctx context.Context, cardRoot string, options skillsOptions, operands []string, in io.Reader, out, errOut io.Writer) error {
	names := append(append([]string(nil), operands...), options.skillNames...)
	if options.all && len(names) > 0 {
		return errors.New("remove --all does not accept skill names")
	}
	if !options.all && len(names) == 0 {
		return errors.New("remove requires a skill name or --all")
	}
	explicitExpected, allExplicit, err := parseExpectedFlags(options.expected, names)
	if err != nil {
		return err
	}
	listed, _, err := executeSkills(ctx, cardRoot, skills.Request{Action: "list"})
	if err != nil {
		return err
	}
	byName := make(map[string]skills.Item, len(listed.Items))
	for _, item := range listed.Items {
		if item.Name != "" && item.ContentHash != "" {
			byName[item.Name] = item
		}
	}
	if options.all {
		names = names[:0]
		for _, item := range listed.Items {
			if (item.Status == skills.StatusInstalled || item.Status == skills.StatusMissing) && item.ContentHash != "" {
				names = append(names, item.Name)
				explicitExpected[item.Name] = item.ContentHash
			}
		}
		if len(names) == 0 {
			return printSkillsJSON(out, []byte(`{"items":[]}`))
		}
		allExplicit = false
	}
	expected := make(map[string]string, len(names))
	previewItems := make([]skills.Item, 0, len(names))
	for _, name := range names {
		hash := explicitExpected[name]
		item, ok := byName[name]
		if hash == "" {
			if !ok || item.ContentHash == "" {
				return fmt.Errorf("SKILL_NOT_FOUND: managed skill %q was not found", name)
			}
			hash = item.ContentHash
		}
		expected[name] = hash
		preview := item
		preview.Name = name
		preview.ContentHash = hash
		if preview.Status == "" {
			preview.Status = skills.StatusInstalled
		}
		previewItems = append(previewItems, preview)
	}
	preview, err := json.Marshal(skills.Result{Items: previewItems})
	if err != nil {
		return errors.New("could not encode preview")
	}
	if err := confirmSkillsAction(in, errOut, preview, options.yes || allExplicit); err != nil {
		return err
	}
	return runSkillsAction(ctx, cardRoot, out, skills.Request{Action: "remove", Names: names, Expected: expected})
}
