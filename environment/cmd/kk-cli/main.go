package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/signal"
	"slices"
	"strings"
	"syscall"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
)

func main() {
	if code, handled := runInternalCommand(os.Args[1:]); handled {
		os.Exit(code)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	_, jsonMode := globalOptions(os.Args[1:])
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
		writeCLIError(os.Stderr, jsonMode, err)
		os.Exit(1)
	}
}

type cliUsageError string

func (e cliUsageError) Error() string { return string(e) }

func globalOptions(args []string) ([]string, bool) {
	if len(args) > 0 && args[0] == "--json" {
		return args[1:], true
	}
	return args, false
}

func run(ctx context.Context, args []string, out io.Writer, readCode func() (string, error)) error {
	args, jsonMode := globalOptions(args)
	return runCommand(ctx, args, jsonMode, out, os.Stderr, readCode)
}

func runCommand(ctx context.Context, args []string, jsonMode bool, out, stderr io.Writer, readCode func() (string, error)) error {
	if len(args) == 0 || (len(args) == 1 && wantsHelp(args[0])) {
		_, err := fmt.Fprintln(out, help)
		return err
	}
	if len(args) == 1 && args[0] == "--version" && !jsonMode {
		_, err := fmt.Fprintln(out, "kk-cli", config.DaemonVersion)
		return err
	}
	group := args[0]
	if len(args) == 1 || (len(args) == 2 && wantsHelp(args[1])) {
		if known, err := groupHelp(out, group); known {
			return err
		}
		return cliUsageError("unknown command; see kk-cli --help")
	}
	action, raw := args[1], args[2:]
	op := executionipc.Operation(group + "." + action)
	spec, known := commandSyntax(string(op))
	if !known {
		return cliUsageError("unknown subcommand; see kk-cli --help")
	}
	if len(raw) == 1 && wantsHelp(raw[0]) {
		return commandHelp(out, string(op), spec)
	}
	invalid := cliUsageError("usage: " + commandUsage(string(op), spec))
	if jsonMode && (group == "daemon" || op == executionipc.EnvExec) {
		return cliUsageError("this command does not support --json")
	}
	if op == executionipc.MCPCall || op == executionipc.MCPList {
		// Dynamic tool arguments, invocation and rendering belong to MCP integration.
		return runToolCommand(ctx, group, action, op, raw, out)
	}
	var argv []string
	if op == executionipc.EnvExec {
		separator := slices.Index(raw, "--")
		if separator < 0 || separator+1 == len(raw) || raw[separator+1] == "" {
			return invalid
		}
		raw, argv = raw[:separator], raw[separator+1:]
	}
	a, ok := parseOperands(spec, raw)
	if !ok {
		return invalid
	}
	canonical := a.canonical()
	if _, studio := executionipc.StudioExecutionSyntax(string(op)); studio {
		if protocol.ValidateExecutionArguments(string(op), canonical) != nil {
			return invalid
		}
	} else if !validLocalOperands(op, a) {
		return invalid
	}
	switch op {
	case "daemon.bind", "daemon.start", "daemon.check":
		return runDaemonCommand(ctx, op, a, out, readCode)
	case "daemon.ide-recovery":
		return runIDERecovery(a, out, invalid)
	case executionipc.EnvExec:
		return streamEnvExec(ctx, executionipc.ExecRequest{Target: a.subject, Workdir: a.options["cwd"], Argv: argv}, out, stderr)
	case executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile:
		if err := resolveLSPPaths(op, &a); err != nil {
			return err
		}
		canonical = a.canonical()
	}
	result, err := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: canonical})
	return writeExecutionResult(out, jsonMode, op, a.options["key"], result, err)
}

func runDaemonCommand(ctx context.Context, op executionipc.Operation, a operands, out io.Writer, readCode func() (string, error)) error {
	store, err := userStore(a.options["card-root"])
	if err != nil {
		return err
	}
	switch op {
	case "daemon.bind":
		if a.options["install-lock-held"] != "" {
			err = store.BindUnderInstallLock(ctx, a.options["studio"], a.options["env"], readCode)
		} else {
			err = store.Bind(ctx, a.options["studio"], a.options["env"], readCode)
		}
		if err != nil {
			return err
		}
		_, err = fmt.Fprintln(out, "Environment card bound.")
		return err
	case "daemon.check":
		return checkDaemon(store, a.subject)
	default:
		return startDaemon(ctx, store, a.subject, a.options["runtime-dir"])
	}
}

func wantsHelp(arg string) bool  { return arg == "--help" || arg == "-h" }
func positional(arg string) bool { return arg != "" && !strings.HasPrefix(arg, "-") }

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
