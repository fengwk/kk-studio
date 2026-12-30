package main

import (
	"fmt"
	"io"
	"maps"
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
	"env.cp":                {Options: "from:ID to:ID src:ABS_PATH dst:ABS_PATH", Summary: "Copy one file between distinct environments without overwriting."},
	"env.exec":              {Subject: "ID", Options: "cwd:ABS_PATH", Summary: "Run a command on another environment. Arguments and streams pass through unchanged. No --json."},
	"resource.download":     {Subject: "URI", Summary: "Download the original file using a complete resource://files/UUID link."},
	"lsp.list":              {Summary: "List language servers and their status in this environment."},
	"lsp.install":           {Subject: "SERVER", Summary: "Install a supported language server listed by lsp list."},
	"lsp.uninstall":         {Subject: "SERVER", Summary: "Uninstall a language server from this environment."},
	"lsp.goto-definition":   {Subject: "PATH", Options: "line:LINE character:CHARACTER?", Summary: "Find the definition at a one-based line and character (default character: 1)."},
	"lsp.workspace-symbols": {Subject: "PATH", Options: "query:QUERY limit:LIMIT?", Summary: "Find workspace symbols matching a query."},
	"lsp.java-decompile":    {Subject: "PATH", Options: "target:TARGET_PATH", Summary: "Read a Java class from a class path or jdt:// target."},
	"mcp.list":              {Subject: "SERVER?", Options: "all-parameters:SWITCH?", Summary: "Discover services, or show one service's tools and parameters."},
	"mcp.call":              {Subject: "SERVER", Options: "tool:TOOL args:JSON?", Summary: "Call one tool using --FIELD VALUE options, --args JSON or --args - (stdin)."},
}

const help = `Usage: kk-cli [--json] GROUP COMMAND [SUBJECT] [OPTIONS]

  space      Locate yourself and find visible resources
  user       Find your own agents and environments
  group      Organize session folders
  session    Create, organize, fork or export sessions
  trash      Manage removed sessions (space owners only)
  thread     Read, search and manage public conversations
  workspace  Inspect directories and saved versions
  schedule   Manage scheduled work
  env        Copy files or run a remote command
  resource   Download an original file
  lsp        Navigate code and manage language servers
  mcp        Discover and call external tools

Host maintenance:
  daemon     Bind, start or check a host daemon; recover IDE drafts
  --version  Print the installed version

Start here: kk-cli space show
Help: kk-cli GROUP --help | kk-cli GROUP COMMAND --help`

func commandSyntax(op string) (executionipc.ExecutionSyntax, bool) {
	if spec, ok := executionipc.StudioExecutionSyntax(op); ok {
		return spec, true
	}
	spec, ok := localSyntax[op]
	return spec, ok
}

func commandUsage(op string, spec executionipc.ExecutionSyntax) string {
	usage := "kk-cli " + strings.Replace(op, ".", " ", 1)
	if spec.Subject != "" {
		subject, optional := strings.CutSuffix(spec.Subject, "?")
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
	text := "Usage: " + commandUsage(op, spec) + "\n\n" + spec.Summary
	switch spec.Subject {
	case "SPACE_TARGET?":
		text += "\nTargets: topics, agents, environments or a visible group or session ID. Omit the target to list collections without pagination."
	case "USER_TARGET?":
		text += "\nTargets: agents or environments. Omit the target to list collections without pagination."
	case "ID?":
		text += "\nOmit the ID to use the current public object."
	}
	for _, field := range []struct{ match, help string }{
		{" in:SPACE_TARGET?", "--in selects topics, agents, environments or a visible group or session ID."},
		{" in:USER_TARGET?", "--in selects agents or environments."},
		{" in:THREAD_SCOPE?", "--in selects a thread, session, group ID or topics."},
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
		text += "\nA parent is root or a group ID from space list."
	}
	if example := commandExamples[op]; example != "" {
		text += "\nExample: kk-cli " + example
	}
	_, err := fmt.Fprintln(w, text)
	return err
}

var commandExamples = map[string]string{
	"space.list":          "space list environments",
	"thread.history":      "thread history 41363177550914048 --limit 10 --detail",
	"thread.send":         "thread send 41363177550914048 --control 41363177550914049 --message 'Include refund cases.'",
	"workspace.diff":      "workspace diff --from 41363177550914048 --to 41363177550914049",
	"lsp.goto-definition": "lsp goto-definition src/Main.java --line 42",
	"daemon.ide-recovery": "daemon ide-recovery list --data-dir /var/lib/kk-studio",
}

func groupHelp(w io.Writer, group string) (bool, error) {
	ops := executionipc.StudioExecutionOperations()
	ops = append(ops, slices.Collect(maps.Keys(localSyntax))...)
	slices.Sort(ops)
	var lines []string
	for _, op := range ops {
		if strings.HasPrefix(op, group+".") {
			spec, _ := commandSyntax(op)
			lines = append(lines, commandUsage(op, spec))
		}
	}
	if len(lines) == 0 {
		return false, nil
	}
	_, err := fmt.Fprintln(w, strings.Join(lines, "\n"))
	return true, err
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
		args = append(args, "--"+name, a.options[name])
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
	// Collection names have no item IDs and cannot be paged.
	if a.subject == "" && (spec.Subject == "SPACE_TARGET?" || spec.Subject == "USER_TARGET?") {
		return a, len(args) == 0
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
