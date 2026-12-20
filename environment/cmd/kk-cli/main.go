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
	"strings"
	"syscall"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

const help = `Usage: kk-cli <command>

  daemon   Bind or start an Environment card
  space    Inspect the current ChatSpace
  session  Read or export conversation history
  env      List Environments, copy files or run a command
  skills   Manage skills on a local Environment card
  mcp      Discover or call host MCP tools
  plugin   Discover or call Plugin tools
  ide-recovery list|export|archive   Inspect or recover managed IDE drafts
  --lsp-profiles, --install-lsp, --lsp-config   Manage language servers
  --version   Print the installed version

Use kk-cli <command> --help for usage.`

var groups = map[string][]string{
	"daemon":  {"bind --studio <origin> --env <uuid> [--card-root <absolute-dir>]", "start <name|uuid> [--card-root <absolute-dir>] [--runtime-dir <absolute-dir>]", "check <name|uuid> [--card-root <absolute-dir>]"},
	"space":   {"inspect [--cursor <cursor>]"},
	"session": {"history [--thread <id>] [--cursor <cursor>]", "export [<session-id>]"},
	"env":     {"list", "cp --from <env> --to <env> <src> <dst>", "exec --env <env> --workdir <dir> -- <cmd...>"},
	"skills":  {"--env <uuid> list [--card-root <dir>]", "--env <uuid> discover <repository> [--ref <ref>] [--skill <name>]... [--pattern <pattern>]... [--card-root <dir>]", "--env <uuid> add <repository> [--ref <ref>] [--commit <commit>] [--skill <name>]... [--pattern <pattern>]... [--yes] [--card-root <dir>]", "--env <uuid> check [--skill <name>]... [--card-root <dir>]", "--env <uuid> update <name>|--all [--commit <commit>] [--expected <hash>] [--yes] [--card-root <dir>]", "--env <uuid> remove <name>...|--all [--expected <hash>]... [--yes] [--card-root <dir>]"},
	"mcp":     {"list [<server>] [--all-parameters]", "call <server>.<tool> [key=value | --key value | --key @path | --args <JSON object>]"},
	"plugin":  {"list [<plugin>] [--all-parameters]", "call <plugin>.<tool> [key=value | --key value | --key @path | --args <JSON object>]"},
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
	if group == "skills" {
		return runSkills(ctx, args[1:], os.Stdin, out, os.Stderr)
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
	if !validOperands(op, operands) {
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

// Validate the command envelope. Arguments keep their original form for the operation handler.
func validOperands(op executionipc.Operation, args []string) bool {
	flags := quietFlags()
	switch op {
	case executionipc.SpaceInspect, executionipc.SessionHistory:
		flags.String("cursor", "", "")
		if op == executionipc.SessionHistory {
			flags.String("thread", "", "")
		}
		return flags.Parse(args) == nil && flags.NArg() == 0
	case executionipc.SessionExport:
		return len(args) == 0 || (len(args) == 1 && positional(args[0]))
	case executionipc.EnvList:
		return len(args) == 0
	case executionipc.EnvCopy:
		_, valid := parseCopy(args)
		return valid
	case executionipc.MCPList, executionipc.PluginList:
		if len(args) > 0 && args[len(args)-1] == "--all-parameters" {
			args = args[:len(args)-1]
		}
		return len(args) == 0 || (len(args) == 1 && positional(args[0]))
	case executionipc.MCPCall, executionipc.PluginCall:
		if len(args) == 0 || !positional(args[0]) {
			return false
		}
		provider, tool, _ := strings.Cut(args[0], ".")
		return provider != "" && tool != ""
	default:
		return false
	}
}
