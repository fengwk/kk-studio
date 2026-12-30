package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"maps"
	"os"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

var localSyntax = map[string]executionipc.ExecutionSyntax{
	"daemon.bind":           {Subject: "", Options: "studio:ORIGIN env:DEPLOYMENT_UUID.ENVIRONMENT_ID card-root:ABS_PATH? install-lock-held:SWITCH?", Summary: "Bind a host card using a Studio binding code."},
	"daemon.start":          {Subject: "CARD", Options: "card-root:ABS_PATH? runtime-dir:ABS_PATH?", Summary: "Start the selected host card by name or DEPLOYMENT_UUID.ENVIRONMENT_ID."},
	"daemon.check":          {Subject: "CARD", Options: "card-root:ABS_PATH?", Summary: "Check the selected host card by name or DEPLOYMENT_UUID.ENVIRONMENT_ID."},
	"daemon.ide-recovery":   {Subject: "ACTION", Options: "data-dir:ABS_PATH draft:HANDLE? output:ABS_PATH?", Summary: "Inspect, export or archive local IDE drafts. ACTION is list, export or archive; export and archive require --draft and --output."},
	"env.cp":                {Path: "environment copy", Options: "from:ID to:ID src:ABS_PATH dst:ABS_PATH", Summary: "Copy one file between distinct environments without overwriting."},
	"env.exec":              {Path: "environment exec", Subject: "ID", Options: "cwd:ABS_PATH", Summary: "Run a command on another environment. Arguments and streams pass through unchanged. No --json."},
	"resource.download":     {Subject: "URI", Summary: "Download the original file using a complete resource://files/UUID link."},
	"lsp.list":              {Summary: "List language servers and their status in this environment."},
	"lsp.install":           {Subject: "SERVER", Summary: "Install a supported language server in this environment."},
	"lsp.uninstall":         {Subject: "SERVER", Summary: "Uninstall a language server from this environment."},
	"lsp.goto-definition":   {Subject: "PATH", Options: "line:LINE character:CHARACTER?", Summary: "Find the definition at a one-based line and character (default character: 1)."},
	"lsp.workspace-symbols": {Subject: "PATH", Options: "query:QUERY limit:LIMIT?", Summary: "Find workspace symbols matching a query."},
	"lsp.java-decompile":    {Subject: "PATH", Options: "target:TARGET_PATH", Summary: "Read a Java class from a class path or jdt:// target."},
	"skill.list":            {Subject: "PACKAGE?", Summary: "List package names and descriptions. Specify a package (e.g. builtin) for skills and absolute SKILL.md paths."},
	"mcp.list":              {Subject: "SERVER?", Options: "all-parameters:SWITCH?", Summary: "Discover services, or show one service's tools and parameters."},
	"mcp.call":              {Subject: "SERVER", Options: "tool:TOOL args:JSON?", Summary: "Call one tool using --FIELD VALUE options, --args JSON or --args - (stdin)."},
}

type command struct {
	op   executionipc.Operation
	spec executionipc.ExecutionSyntax
}

var commands = publicCommands()

func publicCommands() []command {
	var result []command
	for _, op := range executionipc.StudioExecutionOperations() {
		spec, _ := executionipc.StudioExecutionSyntax(op)
		if spec.Path != "" {
			result = append(result, command{executionipc.Operation(op), spec})
		}
	}
	for op, spec := range localSyntax {
		if spec.Path == "" {
			spec.Path = strings.ReplaceAll(op, ".", " ")
		}
		result = append(result, command{executionipc.Operation(op), spec})
	}
	slices.SortFunc(result, func(a, b command) int { return strings.Compare(a.spec.Path, b.spec.Path) })
	return result
}

const unknownCommand = cliUsageError("unknown subcommand; see kk-cli --help")

func resolveCommand(args []string) (command, []string, bool) {
	for _, cmd := range commands {
		words := strings.Fields(cmd.spec.Path)
		if len(args) >= len(words) && slices.Equal(args[:len(words)], words) {
			return cmd, args[len(words):], true
		}
	}
	return command{}, nil, false
}

func showHelp(ctx context.Context, w io.Writer, path []string) error {
	var matches []command
	for _, cmd := range commands {
		words := strings.Fields(cmd.spec.Path)
		if len(words) >= len(path) && slices.Equal(words[:len(path)], path) {
			matches = append(matches, cmd)
		}
	}
	if len(matches) == 0 {
		return unknownCommand
	}
	var allowed []string
	handle := os.Getenv(executionipc.HandleEnv)
	address := os.Getenv(executionipc.AddressEnv)
	if (address == "") != (handle == "") {
		return executionipc.ErrUnavailable
	}
	if handle != "" {
		data, err := executionipc.Call(ctx, address, handle, executionipc.Request{Operation: "cli.capabilities"})
		if err != nil {
			return err
		}
		var result struct {
			Operations []string `json:"operations"`
		}
		if json.Unmarshal(data, &result) != nil || result.Operations == nil {
			return executionipc.ErrUnavailable
		}
		allowed = result.Operations
	}
	var lines []string
	for _, cmd := range matches {
		words := strings.Fields(cmd.spec.Path)
		if handle != "" && (words[0] == "daemon" || !slices.Contains(allowed, string(cmd.op))) {
			continue
		}
		if len(words) == len(path) {
			return commandHelp(w, string(cmd.op), cmd.spec)
		}
		if len(path) == 0 {
			if len(lines) == 0 || lines[len(lines)-1] != words[0] {
				lines = append(lines, words[0])
			}
		} else {
			lines = append(lines, commandUsage(string(cmd.op), cmd.spec))
		}
	}
	if len(path) == 0 {
		if len(lines) == 0 {
			_, err := fmt.Fprintln(w, "No commands available for this execution.")
			return err
		}
		text := "Usage: kk-cli [--json] GROUP [RESOURCE] COMMAND [SUBJECT] [OPTIONS]\n\n" + strings.Join(lines, "\n")
		if handle == "" {
			text += "\n\ndaemon: bind, start or check a host daemon; recover IDE drafts\n--version: print the installed version\nNon-daemon commands require an active execution."
		}
		_, err := fmt.Fprintln(w, text+"\nHelp: kk-cli GROUP [RESOURCE] [COMMAND] --help")
		return err
	}
	if len(lines) == 0 {
		return unknownCommand
	}
	_, err := fmt.Fprintln(w, strings.Join(lines, "\n"))
	return err
}

func commandUsage(op string, spec executionipc.ExecutionSyntax) string {
	usage := "kk-cli " + spec.Path
	if spec.Subject != "" {
		subject, optional := strings.CutSuffix(spec.Subject, "?")
		switch op {
		case "thread.list":
			subject = "SESSION_ID"
		case "space.list":
			subject = "FOLDER_ID"
		case "workspace.compare":
			subject = "SOURCE_THREAD_ID"
		}
		if optional {
			subject = "[" + subject + "]"
		}
		usage += " " + subject
	}
	for _, field := range strings.Fields(spec.Options) {
		name, kind, _ := strings.Cut(field, ":")
		kind, optional := strings.CutSuffix(kind, "?")
		if name == "install-lock-held" {
			continue // Installer-only flag.
		}
		option := "--" + name
		if kind != "SWITCH" {
			option += " " + kind
		}
		if optional {
			option = "[" + option + "]"
		}
		usage += " " + option
	}
	if op == "mcp.call" {
		usage += " [--FIELD VALUE ...]"
	}
	if op == "env.exec" {
		usage += " -- COMMAND [ARG ...]"
	}
	return usage
}

func commandHelp(w io.Writer, op string, spec executionipc.ExecutionSyntax) error {
	if op == "workspace.compare" {
		spec.Summary = "Compare a stable source branch with the current target (both MANAGED, same session and environment). Use the source's current headEntryId for --head. Read manifestPath for fixed history and file materials; no merge is applied."
	}
	text := "Usage: " + commandUsage(op, spec) + "\n\n" + spec.Summary
	if spec.Subject == "ID?" && op != "space.list" {
		text += "\nOmit the ID to use the current object."
	}
	for _, field := range []struct{ match, help string }{
		{" trigger:JSON", "CONTINUE and BRANCH require --thread. Only NEW_SESSION accepts --parent and requires --environment and --workspace-mode."},
		{" confirmation:UUID?", "Omit --confirmation to request confirmation in the web UI. Only submit the one-time UUID provided by the signed-in user; never confirm on the user's behalf."},
		{" attachments:IDS", "Supply attachment IDs separated by commas."},
		{" data:JSON", "Use --data - to read a JSON object from stdin."},
		{" in:THREAD_SCOPE?", "--in selects a thread, session, folder ID or topics."},
		{" limit:LIMIT?", "Limit: 1–100 (default 20)."},
		{" from:ID?", "For the next page, pass the last matching ID as --from."},
		{" key:UUID?", "A UUID key is generated if omitted. Keep the original key to check delivery or retry the same request."},
		{" workspace-mode:MODE", "MANAGED forbids --cwd; EXISTING requires an absolute --cwd."},
	} {
		if field.help != "" && strings.Contains(" "+spec.Options, field.match) {
			text += "\n" + field.help
		}
	}
	if strings.Contains(spec.Options, ":PARENT") {
		text += "\nA parent is root or a folder ID."
	}
	if example := commandExamples[op]; example != "" {
		text += "\nExample: kk-cli " + spec.Path + " " + example
	}
	_, err := fmt.Fprintln(w, text)
	return err
}

var commandExamples = map[string]string{
	"space.list":          "--space 123",
	"thread.history":      "41363177550914048 --limit 10 --detail",
	"thread.send":         "41363177550914048 --control 41363177550914049 --message 'Include refund cases.'",
	"workspace.diff":      "--from 41363177550914048 --to 41363177550914049",
	"lsp.goto-definition": "src/Main.java --line 42",
	"daemon.ide-recovery": "list --data-dir /var/lib/kk-studio",
}

type operands struct {
	subject string
	options map[string]string
}

func (a operands) canonical() []string {
	args := make([]string, 0, 1+2*len(a.options))
	if a.subject != "" {
		args = append(args, a.subject)
	}
	for _, name := range slices.Sorted(maps.Keys(a.options)) {
		if name != "confirmation" {
			args = append(args, "--"+name, a.options[name])
		}
	}
	if confirmation, ok := a.options["confirmation"]; ok {
		args = append(args, "--confirmation", confirmation)
	}
	return args
}

// Parse only the public CLI syntax. A value beginning with -- can be supplied using --name=value.
func parseOperands(spec executionipc.ExecutionSyntax, args []string) (operands, bool) {
	a := operands{options: make(map[string]string)}
	if spec.Subject != "" {
		kind, optional := strings.CutSuffix(spec.Subject, "?")
		if len(args) > 0 && positional(args[0]) {
			if !protocol.ValidExecutionValue(kind, args[0]) {
				return a, false
			}
			a.subject, args = args[0], args[1:]
		} else if !optional {
			return a, false
		}
	}
	fields := make(map[string]string)
	for _, field := range strings.Fields(spec.Options) {
		name, kind, _ := strings.Cut(field, ":")
		fields[name] = kind
	}
	for len(args) > 0 {
		arg, ok := strings.CutPrefix(args[0], "--")
		if !ok {
			return a, false
		}
		args = args[1:]
		name, value, inline := strings.Cut(arg, "=")
		kind, _ := strings.CutSuffix(fields[name], "?")
		if kind == "" || a.options[name] != "" {
			return a, false
		}
		if kind == "SWITCH" {
			if inline {
				return a, false
			}
			value = "true"
		} else if !inline {
			if len(args) == 0 || strings.HasPrefix(args[0], "--") {
				return a, false
			}
			value, args = args[0], args[1:]
		}
		if name == "data" {
			const maxDataBytes = 4096 * 4
			data := []byte(value)
			if value == "-" {
				var err error
				data, err = io.ReadAll(io.LimitReader(os.Stdin, maxDataBytes+1))
				if err != nil {
					return a, false
				}
			}
			var compact bytes.Buffer
			if len(data) > maxDataBytes || json.Compact(&compact, data) != nil {
				return a, false
			}
			value = compact.String()
		}
		if !protocol.ValidExecutionValue(kind, value) {
			return a, false
		}
		a.options[name] = value
	}
	for name, kind := range fields {
		if a.options[name] != "" {
			continue
		}
		if !strings.HasSuffix(kind, "?") {
			return a, false
		}
		switch name {
		case "limit":
			a.options[name] = "20"
		case "key":
			a.options[name] = uuid.New()
		}
	}
	return a, true
}

func validLocalOperands(op executionipc.Operation, a operands) bool {
	for _, value := range a.canonical() {
		if !utf8.ValidString(value) || strings.IndexFunc(value, unicode.IsControl) >= 0 {
			return false
		}
	}
	switch op {
	case executionipc.EnvCopy:
		return a.options["from"] != a.options["to"]
	case executionipc.ResourceDownload:
		id, ok := strings.CutPrefix(a.subject, "resource://files/")
		return ok && uuid.Canonical(id)
	}
	return true
}
