package main

import (
	"context"
	"errors"
	"io"
	"strings"

	"github.com/fengwk/kk-studio/daemon/internal/card"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/native"
)

func startDaemon(ctx context.Context, store card.Store, selector, distribution string) error {
	return runCard(ctx, store, selector, distribution, startProcessSupervision)
}

func runCard(ctx context.Context, store card.Store, selector, distribution string, startSupervision func(*error) (native.UpdateSupervisor, func(), error)) (err error) {
	running, err := store.Open(selector)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, running.Close()) }()

	meta := running.Metadata
	initial, err := config.LoadCardConfig(running.DataDir, distribution, meta.EnvironmentID, meta.StudioOrigin, meta.StudioPublicKey)
	if err != nil {
		return err
	}
	// Forwarding and execution-handle issuance are wired by the execution slices.
	ipc, err := executionipc.Listen(new(executionipc.Registry), nil)
	if err != nil {
		return errors.New("could not start local execution IPC")
	}
	defer func() { err = errors.Join(err, ipc.Close()) }()

	runtime := productionRuntime{token: running.Token(), studioKey: meta.StudioPublicKey, studioOrigin: meta.StudioOrigin}
	return runtime.run(ctx, initial, startSupervision)
}

func runInternalCommand(args []string) (int, bool) {
	if len(args) == 0 {
		return 0, false
	}
	switch args[0] {
	case "__native-helper":
		return native.HelperMain(args[1:]), true
	case "install-lock":
		return native.LockHelperMain(args[1:]), true
	case loginEnvironmentCommand:
		return loginEnvironmentMain(args[1:]), true
	default:
		return 0, false
	}
}

func safeError(err error) string {
	if errors.Is(err, context.Canceled) {
		return "operation cancelled"
	}
	return strings.NewReplacer("\r", " ", "\n", " ", "\x00", " ").Replace(err.Error())
}

// runMaintenance dispatches top-level host administration commands shared with the CLI tests.
func runMaintenance(ctx context.Context, args []string, stdout, stderr io.Writer) (bool, int) {
	if handled, code := runLSPCLI(ctx, args, stdout, stderr); handled {
		return true, code
	}
	return runIDERecoveryCLI(args, stdout, stderr)
}
