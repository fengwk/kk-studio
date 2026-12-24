package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"strings"
	"sync"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

type executionForwarder struct {
	mu          sync.RWMutex
	handler     executionipc.Handler
	execHandler executionipc.ExecHandler
}

func (f *executionForwarder) call(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
	f.mu.RLock()
	handler := f.handler
	f.mu.RUnlock()
	if handler == nil {
		return nil, executionipc.ErrUnavailable
	}
	return handler(ctx, identity, request)
}

func (f *executionForwarder) attach(handler executionipc.Handler, execHandlers ...executionipc.ExecHandler) {
	f.mu.Lock()
	f.handler = handler
	if len(execHandlers) > 0 {
		f.execHandler = execHandlers[0]
	}
	f.mu.Unlock()
}

func checkDaemon(store card.Store, selector string) error {
	metadata, dataDir, err := store.Check(selector)
	if err != nil {
		return err
	}
	_, err = loadCardConfig(metadata, dataDir, "")
	return err
}

func loadCardConfig(metadata card.Metadata, dataDir, distribution string) (config.DaemonConfig, error) {
	return config.LoadCardConfig(dataDir, distribution, metadata.EnvironmentID, metadata.StudioOrigin, metadata.StudioPublicKey)
}

func startDaemon(ctx context.Context, store card.Store, selector, distribution string) error {
	return runCard(ctx, store, selector, distribution, startProcessSupervision)
}

func runCard(ctx context.Context, store card.Store, selector, distribution string, startSupervision func(config.DaemonConfig, *error) (native.UpdateSupervisor, func(), error)) (err error) {
	running, err := store.Open(selector)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, running.Close()) }()

	meta := running.Metadata
	initial, err := loadCardConfig(meta, running.DataDir, distribution)
	if err != nil {
		return err
	}
	cliExecutable, err := os.Executable()
	if err != nil {
		return errors.New("could not resolve kk-cli executable")
	}
	registry := new(executionipc.Registry)
	forwarder := new(executionForwarder)
	ipc, err := executionipc.Listen(registry, forwarder.call, forwarder.exec)
	if err != nil {
		return errors.New("could not start local execution IPC")
	}
	defer func() { err = errors.Join(err, ipc.Close()) }()

	runtime := productionRuntime{
		token: running.Token(), studioKey: meta.StudioPublicKey, studioOrigin: meta.StudioOrigin,
		executionRegistry: registry, executionIPCAddress: ipc.Addr(), executionForwarder: forwarder,
		cliExecutable: cliExecutable,
	}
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
