package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strings"
	"syscall"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

const help = `Usage: kk-cli <command>

  daemon   Bind or start an Environment card
  space    Inspect the current ChatSpace
  workspace Inspect Workspace state, checkpoints and diffs
  session  Read or export conversation history, or create a session
  thread   Branch, send, stop or wait on public Threads
  env      List Environments, copy files or run a command
  mcp      Discover or call host MCP tools
  lsp      Query language servers in the current Agent execution
  plugin   Discover or call Plugin tools
  ide-recovery list|export|archive   Inspect or recover managed IDE drafts
  --lsp-profiles, --install-lsp, --lsp-config   Manage language servers
  --version   Print the installed version

Use kk-cli <command> --help for usage.`

var groups = map[string][]string{
	"daemon":    {"bind --studio <origin> --env <uuid> [--card-root <absolute-dir>]", "start <name|uuid> [--card-root <absolute-dir>] [--runtime-dir <absolute-dir>]", "check <name|uuid> [--card-root <absolute-dir>]"},
	"space":     {"inspect [--cursor <cursor>]"},
	"workspace": {"inspect --thread <uuid>", "checkpoint --thread <uuid> --entry <uuid>", "diff --thread <uuid> --from <uuid> --to <uuid>"},
	"session": {
		"history [--thread <id>] [--cursor <cursor>]",
		"export [<session-id>]",
		"create --key <uuid> --agent <uuid> --environment <uuid> --title <text> --message <text> [--cwd <absolute-dir>]",
	},
	"thread": {
		"branch --key <uuid> --thread <uuid> --agent <uuid> --title <text> --message <text> (--head <uuid> | --entry <uuid>)",
		"send --key <uuid> --thread <uuid> --message <text> (--head <uuid> --agent <uuid> | --control <uuid>)",
		"stop --key <uuid> --thread <uuid> --control <uuid>",
		"wait --thread <uuid> --sequence <n> [--timeout <n>]",
	},
	"env":    {"list", "cp --from <env> --to <env> <src> <dst>", "exec --env <env> --workdir <dir> -- <cmd...>"},
	"mcp":    {"list [<server>] [--all-parameters]", "call <server>.<tool> [key=value | --key value | --key @path | --args <JSON object>]"},
	"lsp":    {"goto-definition <path> <line> [<character>]", "workspace-symbols <path> <query> [<limit>]", "java-decompile <path> <target>"},
	"plugin": {"list [<plugin>] [--all-parameters]", "call <plugin>.<tool> [key=value | --key value | --key @path | --args <JSON object>]"},
}

func main() {
	if code, handled := runInternalCommand(os.Args[1:]); handled {
		os.Exit(code)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	if handled, code := runMaintenance(ctx, os.Args[1:], os.Stdout, os.Stderr); handled {
		stop()
		os.Exit(code)
	}
	err := run(ctx, os.Args[1:], os.Stdout, func() (string, error) {
		return readBindingCode(ctx, os.Stdin, os.Stderr)
	})
	stop()
	if errors.Is(err, daemonruntime.ErrRegistrationRejected) {
		// This is a deliberate stop: service managers must not restart this instance.
		fmt.Fprintln(os.Stderr, "kk-cli: daemon stopped: Studio rejected registration. The card is invalid or the protocol is incompatible; rebind the card or upgrade kk-cli, then start the service again.")
		return
	}
	if err != nil {
		var remoteErr *remoteExitError
		if errors.As(err, &remoteErr) {
			os.Exit(int(remoteErr.code))
		}
		var cliErr *toolcli.CLIError
		if errors.As(err, &cliErr) {
			fmt.Fprintln(os.Stdout, string(cliErr.JSON()))
		} else {
			fmt.Fprintln(os.Stderr, "kk-cli:", err)
		}
		os.Exit(1)
	}
}

func run(ctx context.Context, args []string, out io.Writer, readCode func() (string, error)) error {
	if len(args) == 0 || (len(args) == 1 && wantsHelp(args[0])) {
		_, err := fmt.Fprintln(out, help)
		return err
	}
	if len(args) == 1 && args[0] == "--version" {
		_, err := fmt.Fprintln(out, "kk-cli", config.DaemonVersion)
		return err
	}
	group := args[0]
	commands, ok := groups[group]
	if !ok {
		return errors.New("unknown command; see kk-cli --help")
	}
	if len(args) == 1 || (len(args) == 2 && wantsHelp(args[1])) {
		for _, command := range commands {
			if _, err := fmt.Fprintf(out, "kk-cli %s %s\n", group, command); err != nil {
				return err
			}
		}
		return nil
	}
	action, operands := args[1], args[2:]
	var usage string
	for _, command := range commands {
		if name, _, _ := strings.Cut(command, " "); action == name {
			usage = "kk-cli " + group + " " + command
			break
		}
	}
	if usage == "" {
		return fmt.Errorf("unknown subcommand; see kk-cli %s --help", group)
	}
	if len(operands) == 1 && wantsHelp(operands[0]) {
		_, err := fmt.Fprintln(out, "Usage:", usage)
		return err
	}
	invalid := errors.New("usage: " + usage)
	op := executionipc.Operation(group + "." + action)
	if op == executionipc.MCPList || op == executionipc.PluginList || op == executionipc.MCPCall || op == executionipc.PluginCall {
		return runToolCommand(ctx, group, action, op, operands, out)
	}
	switch op {
	case executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile:
		return runLSPQuery(ctx, op, operands, out)
	case "daemon.bind":
		flags := quietFlags()
		studio, id := flags.String("studio", "", ""), flags.String("env", "", "")
		root := flags.String("card-root", "", "")
		installLockHeld := flags.Bool("install-lock-held", false, "")
		if err := flags.Parse(operands); err != nil || flags.NArg() != 0 || *studio == "" || *id == "" {
			return invalid
		}
		store, err := userStore(*root)
		if err != nil {
			return err
		}
		if *installLockHeld {
			err = store.BindUnderInstallLock(ctx, *studio, *id, readCode)
		} else {
			err = store.Bind(ctx, *studio, *id, readCode)
		}
		if err != nil {
			return err
		}
		_, err = fmt.Fprintln(out, "Environment card bound.")
		return err
	case "daemon.start", "daemon.check":
		if len(operands) == 0 || !positional(operands[0]) {
			return invalid
		}
		flags := quietFlags()
		root := flags.String("card-root", "", "")
		var distribution string
		if op == "daemon.start" {
			flags.StringVar(&distribution, "runtime-dir", "", "")
		}
		if err := flags.Parse(operands[1:]); err != nil || flags.NArg() != 0 || (distribution != "" && !filepath.IsAbs(distribution)) {
			return invalid
		}
		store, err := userStore(*root)
		if err != nil {
			return err
		}
		if op == "daemon.check" {
			return checkDaemon(store, operands[0])
		}
		return startDaemon(ctx, store, operands[0], distribution)
	}
	if op == executionipc.EnvExec {
		return runEnvExec(ctx, operands, out, os.Stderr)
	}
	operands, valid := canonicalOperands(op, operands)
	if !valid {
		return invalid
	}
	result, err := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: operands})
	if err != nil {
		return err
	}
	if op == executionipc.EnvCopy {
		if err := copyCLIResult(result); err != nil {
			return err
		}
	}
	_, err = fmt.Fprintln(out, string(result))
	return err
}

func wantsHelp(arg string) bool  { return arg == "--help" || arg == "-h" }
func positional(arg string) bool { return arg != "" && !strings.HasPrefix(arg, "-") }

func quietFlags() *flag.FlagSet {
	flags := flag.NewFlagSet("kk-cli", flag.ContinueOnError)
	flags.SetOutput(io.Discard) // flag errors can contain raw input.
	return flags
}

func userStore(root string) (card.Store, error) {
	if root != "" {
		return card.NewStoreAt(root)
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return card.Store{}, errors.New("cannot locate the user home directory")
	}
	return card.NewStore(home)
}

// canonicalOperands validates the arguments of a forwarded command. Flags become separate
// name and value operands, the only form the operation handlers read.
func canonicalOperands(op executionipc.Operation, args []string) ([]string, bool) {
	switch op {
	case executionipc.SpaceInspect:
		return canonicalFlags(args, "cursor")
	case executionipc.SessionHistory:
		return canonicalFlags(args, "cursor", "thread")
	case executionipc.SessionExport:
		return args, len(args) == 0 || (len(args) == 1 && positional(args[0]))
	case executionipc.WorkspaceInspect, executionipc.WorkspaceCheckpoint, executionipc.WorkspaceDiff,
		executionipc.SessionCreate, executionipc.ThreadBranch, executionipc.ThreadSend,
		executionipc.ThreadStop, executionipc.ThreadWait:
		return canonicalDelegateOperands(op, args)
	case executionipc.EnvList:
		return args, len(args) == 0
	case executionipc.EnvCopy:
		_, valid := parseCopy(args)
		return args, valid
	default:
		return nil, false
	}
}

func canonicalDelegateOperands(op executionipc.Operation, args []string) ([]string, bool) {
	var allowed []string
	switch op {
	case executionipc.WorkspaceInspect:
		allowed = []string{"thread"}
	case executionipc.WorkspaceCheckpoint:
		allowed = []string{"entry", "thread"}
	case executionipc.WorkspaceDiff:
		allowed = []string{"from", "thread", "to"}
	case executionipc.SessionCreate:
		allowed = []string{"agent", "cwd", "environment", "key", "message", "title"}
	case executionipc.ThreadBranch:
		allowed = []string{"agent", "entry", "head", "key", "message", "thread", "title"}
	case executionipc.ThreadSend:
		allowed = []string{"agent", "control", "head", "key", "message", "thread"}
	case executionipc.ThreadStop:
		allowed = []string{"control", "key", "thread"}
	case executionipc.ThreadWait:
		allowed = []string{"sequence", "thread", "timeout"}
	}
	permitted := make(map[string]bool, len(allowed))
	for _, name := range allowed {
		permitted[name] = true
	}
	values := make(map[string]string, len(allowed))
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if !strings.HasPrefix(arg, "--") || len(arg) <= 2 {
			return nil, false
		}
		name, value, inline := strings.Cut(arg[2:], "=")
		if !permitted[name] {
			return nil, false
		}
		if !inline {
			if i+1 >= len(args) || strings.HasPrefix(args[i+1], "--") {
				return nil, false
			}
			i++
			value = args[i]
		}
		if value == "" {
			return nil, false
		}
		if _, duplicate := values[name]; duplicate {
			return nil, false
		}
		values[name] = value
	}
	names := make([]string, 0, len(values))
	for name := range values {
		names = append(names, name)
	}
	slices.Sort(names)
	canonical := make([]string, 0, len(names)*2)
	for _, name := range names {
		canonical = append(canonical, "--"+name, values[name])
	}
	if protocol.ValidateExecutionArguments(string(op), canonical) != nil {
		return nil, false
	}
	return canonical, true
}

func canonicalFlags(args []string, names ...string) ([]string, bool) {
	flags := quietFlags()
	for _, name := range names {
		flags.String(name, "", "")
	}
	if flags.Parse(args) != nil || flags.NArg() != 0 {
		return nil, false
	}
	operands := []string{}
	flags.Visit(func(f *flag.Flag) { operands = append(operands, "--"+f.Name, f.Value.String()) })
	return operands, true
}
