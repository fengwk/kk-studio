package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/capability"
	"github.com/fengwk/kk-studio/daemon/internal/card"
	"github.com/fengwk/kk-studio/daemon/internal/coding"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/ide"
	"github.com/fengwk/kk-studio/daemon/internal/lsp"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/transport"
	"github.com/fengwk/kk-studio/daemon/internal/update"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

type productionRuntime struct {
	updateRunner update.Runner
	token        string
	studioKey    string
	studioOrigin string
}

func (r productionRuntime) Run(ctx context.Context, initial config.DaemonConfig) (runErr error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return productionFailure("daemon environment card is unavailable", err)
	}
	store, err := card.NewStore(home)
	if err != nil {
		return productionFailure("daemon environment card is unavailable", err)
	}
	running, err := store.Open(initial.EnvironmentID)
	if err != nil {
		return productionFailure("daemon environment card is unavailable", err)
	}
	defer func() { runErr = errors.Join(runErr, running.Close()) }()
	if running.Metadata.EnvironmentID != initial.EnvironmentID {
		return productionFailure("daemon environment card does not match configuration", errors.New("environment identity mismatch"))
	}
	r.token = running.Token()
	r.studioKey = running.Metadata.StudioPublicKey
	r.studioOrigin = running.Metadata.StudioOrigin
	return r.run(ctx, initial, startProcessSupervision)
}

func (r productionRuntime) run(ctx context.Context, initial config.DaemonConfig, startSupervision func(*error) (native.UpdateSupervisor, func(), error)) (runErr error) {
	if _, err := config.ReleaseKey(runtime.GOOS, runtime.GOARCH); err != nil {
		return productionFailure("daemon platform is unsupported", err)
	}
	// The directory lock is held for the whole daemon lifetime: it is acquired before process
	// supervision starts and released after the supervisor's shutdown attempt.
	temporaryResources, cleanupDataDirectory, err := prepareDataDirectory(initial, &runErr)
	if err != nil {
		return err
	}
	defer cleanupDataDirectory()
	cleanupCtx, stopTempCleanup := context.WithCancel(ctx)
	tempDone := make(chan struct{})
	go func() {
		defer close(tempDone)
		temporaryResources.RunCleanup(cleanupCtx)
	}()
	defer func() { stopTempCleanup(); <-tempDone }()
	processes, cleanupProcesses, err := startSupervision(&runErr)
	if err != nil {
		return err
	}
	defer cleanupProcesses()
	networks, cleanupNetworks, err := startNetworks(initial, &runErr)
	if err != nil {
		return err
	}
	defer cleanupNetworks()
	tracker, ok := processes.(native.DescendantTracker)
	if !ok {
		return productionFailure("native descendant tracking is unavailable", errors.New("supervisor does not implement descendant tracking"))
	}
	instanceID := uuid.New()
	loadLogin := func(ctx context.Context, bash string) ([]string, error) {
		return loadLoginEnvironment(ctx, processes, bash)
	}
	lspFacade, cleanupLSP, err := startLanguageServers(ctx, &initial, processes, loadLogin, &runErr)
	if err != nil {
		if errors.Is(err, context.Canceled) && !errors.Is(err, errLoginEnvironmentCleanup) {
			return nil
		}
		return err
	}
	defer cleanupLSP()
	ideService, cleanupIDE, err := startIDEService(initial, processes, tracker, instanceID, &runErr)
	if err != nil {
		return err
	}
	defer cleanupIDE()
	environmentConfig, err := startEnvironmentConfig(initial, lspFacade, networks, loadLogin)
	if err != nil {
		return err
	}
	core, resourceControl, err := r.assembleRuntime(initial, productionAssembly{
		processes:          processes,
		networks:           networks,
		temporaryResources: temporaryResources,
		instanceID:         instanceID,
		lspFacade:          lspFacade,
		ideService:         ideService,
		environmentConfig:  environmentConfig,
	})
	if err != nil {
		return err
	}
	resourceControl.runtime = core
	if err := core.Run(ctx); err != nil {
		return productionFailure("daemon runtime execution failed", err)
	}
	return nil
}

// startProcessSupervision owns the OS process tree for the daemon's lifetime.
func startProcessSupervision(runErr *error) (native.UpdateSupervisor, func(), error) {
	processes, err := native.NewSupervisor()
	if err != nil {
		return nil, nil, productionFailure("native process supervision is unavailable", err)
	}
	return processes, func() {
		recordCleanupFailure(runErr, "native process supervision shutdown failed", processes.Close(context.Background()))
	}, nil
}

// prepareDataDirectory creates the private data directory, holds its single-instance lock, and opens the managed temporary resource store.
func prepareDataDirectory(initial config.DaemonConfig, runErr *error) (*temp.Manager, func(), error) {
	if err := native.EnsurePrivateDirectory(initial.DataDir); err != nil {
		return nil, nil, productionFailure("daemon data directory is unavailable", err)
	}
	directoryLock, err := native.AcquireDirectoryLock(initial.DataDir, native.DaemonLockFileName)
	if err != nil {
		return nil, nil, productionFailure("daemon directory lock is unavailable", err)
	}
	releaseLock := func() {
		recordCleanupFailure(runErr, "daemon directory lock release failed", directoryLock.Close())
	}
	// The lock can be released by a crash or after a failed supervisor shutdown. Even a clean
	// process shutdown does not persist proof that the editor no longer needs its descriptors.
	if hasPossibleIDEOrphan(initial.DataDir) {
		slog.Info("Possible IDE orphan descriptors retained", "resource", "ide/views", "reason", "previous process exit and draft safety are not proven")
	}
	temporaryResources, err := temp.Open(initial.DataDir, initial.EnvironmentID)
	if err != nil {
		releaseLock()
		return nil, nil, productionFailure("temporary resource storage is unavailable", err)
	}
	return temporaryResources, releaseLock, nil
}

// startNetworks binds the outbound client to the initially applied proxy policy.
func startNetworks(initial config.DaemonConfig, runErr *error) (*networkRuntimeStore, func(), error) {
	initialPolicy, err := proxyPolicy(initial)
	if err != nil {
		return nil, nil, productionFailure("initial proxy configuration is invalid", err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(initialPolicy))
	return networks, func() {
		recordCleanupFailure(runErr, "outbound network shutdown failed", networks.close())
	}, nil
}

func startLanguageServers(ctx context.Context, initial *config.DaemonConfig, processes native.Supervisor, load loginEnvironmentLoader, runErr *error) (*lsp.Facade, func(), error) {
	environment, err := prepareLoginEnvironment(ctx, initial, load)
	servers := initial.LSP
	if err != nil {
		if errors.Is(err, context.Canceled) {
			if errors.Is(err, errLoginEnvironmentCleanup) {
				return nil, nil, productionFailure("initial Bash login environment is unavailable", err)
			}
			return nil, nil, err
		}
		slog.Error("initial Bash login environment is unavailable; LSP disabled until configuration is applied", "error", err)
		// An empty PATH alone would still allow absolute executable paths.
		servers = nil
	}
	lspFacade := lsp.NewFacade(processes, lsp.PoolOptions{})
	initialLSP, err := lspFacade.Prepare(servers, environment)
	if err != nil {
		return nil, nil, productionFailure("initial language-server configuration is invalid", err)
	}
	if err := initialLSP.Publish(); err != nil {
		return nil, nil, productionFailure("initial language-server configuration could not be published", err)
	}
	return lspFacade, func() {
		recordCleanupFailure(runErr, "language-server shutdown failed", lspFacade.Close())
	}, nil
}

func startIDEService(initial config.DaemonConfig, processes native.Supervisor, tracker native.DescendantTracker, instanceID string, runErr *error) (*ide.Service, func(), error) {
	ideService, err := ide.NewService(initial, processes, tracker, ide.ServiceOptions{
		DaemonInstanceID: instanceID,
		OnEvent: func(event ide.IdeServiceEvent) {
			if event.Kind == "expiry-deferred" {
				slog.Warn("IDE lease cleanup deferred to preserve drafts", "viewId", event.ViewID)
			}
		},
	})
	if err != nil {
		return nil, nil, productionFailure("managed IDE service could not be initialized", err)
	}
	return ideService, func() {
		closeCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		recordCleanupFailure(runErr, "managed IDE shutdown failed", ideService.Close(closeCtx))
	}, nil
}

func startEnvironmentConfig(initial config.DaemonConfig, lspFacade *lsp.Facade, networks *networkRuntimeStore, load loginEnvironmentLoader) (*daemonruntime.EnvironmentConfigRuntime, error) {
	status := daemonruntime.NewStatusTracker()
	environmentConfig, err := daemonruntime.NewEnvironmentConfigRuntime(daemonruntime.EnvironmentConfigOptions{
		Initial: initial,
		Status:  status,
		Prepare: prepareProductionEnvironment(lspFacade, networks, load),
		Report:  func(err error) { slog.Error("environment configuration could not be applied", "error", err) },
	})
	if err != nil {
		return nil, productionFailure("environment configuration runtime could not be initialized", err)
	}
	return environmentConfig, nil
}

// productionAssembly is the set of already-started services the runtime session is built from.
type productionAssembly struct {
	processes          native.UpdateSupervisor
	networks           *networkRuntimeStore
	temporaryResources *temp.Manager
	instanceID         string
	lspFacade          *lsp.Facade
	ideService         *ide.Service
	environmentConfig  *daemonruntime.EnvironmentConfigRuntime
}

// assembleRuntime wires the started services into the runtime session, sharing the environment
// config runtime's status tracker so both observe the same published configuration.
func (r productionRuntime) assembleRuntime(initial config.DaemonConfig, assembly productionAssembly) (*daemonruntime.Runtime, *runtimeResourceControl, error) {
	hostInfo, err := daemonruntime.DetectHostInfo()
	if err != nil {
		return nil, nil, productionFailure("daemon host facts are unavailable", err)
	}
	environmentConfig := assembly.environmentConfig
	registered := false // The runtime serializes connection attempts.
	connections := connectionFactory(func(ctx context.Context, observer daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
		applied := environmentConfig.Current()
		applied.StudioURL = r.studioOrigin
		connection, err := transport.Dial(ctx, transport.DialConfig{
			Applied: applied, InstanceID: assembly.instanceID,
			Token: r.token, StudioPublicKey: r.studioKey,
			Observer: observer, Resolver: assembly.ideService,
		})
		if err != nil {
			if registered && errors.Is(err, daemonruntime.ErrRegistrationRejected) {
				// A previous route may still be leased after an abrupt disconnect. The
				// responder deliberately does not distinguish it from invalid credentials.
				return nil, errors.New("daemon re-registration rejected")
			}
			return nil, err
		}
		registered = true
		return connection, nil
	})
	resourceControl := &runtimeResourceControl{}
	declarations, err := capability.Declare(productionCapabilities(assembly.lspFacade, assembly.temporaryResources))
	if err != nil {
		return nil, nil, productionFailure("daemon capability declarations are incomplete", err)
	}
	capabilities := make(map[string]daemonruntime.CapabilityExecutor, len(declarations))
	for _, declaration := range declarations {
		capabilities[declaration.ID] = declaration.Execute
	}
	updateRunner := r.updateRunner
	if updateRunner == nil {
		updateRunner = &productionUpdateRunner{current: environmentConfig.Current, processes: assembly.processes}
	}
	core, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
		EnvironmentID: initial.EnvironmentID,
		DaemonVersion: config.DaemonVersion,
		Connections:   connections,
		Capabilities:  capabilities,
		Processes:     assembly.processes,
		FileChanged: func(path string) {
			assembly.lspFacade.FileChanged(path)
			assembly.ideService.FileChanged(path)
		},
		Resources:             dynamicResourceUploader{networks: assembly.networks, control: resourceControl},
		HostInfo:              hostInfo,
		EnvironmentConfig:     environmentConfig,
		Status:                environmentConfig.StatusTracker(),
		InvocationJournalPath: filepath.Join(initial.DataDir, "runtime-invocations.json"),
		Update:                updateRunner,
		IDE:                   assembly.ideService,
		ReportError:           func(err error) { slog.Error("daemon runtime operation failed", "error", err) },
	})
	if err != nil {
		return nil, nil, productionFailure("daemon runtime could not be initialized", err)
	}
	return core, resourceControl, nil
}

// productionCapabilities is the single registration point for daemon capabilities. The
// runtime and the production assembly test consume this map so every registered capability
// carries the same execution-exit obligations.
func productionCapabilities(lspFacade *lsp.Facade, temporaryResources *temp.Manager) map[string]daemonruntime.CapabilityExecutor {
	capabilities := coding.Provider{Temp: temporaryResources, LSPStatus: func(file string) (string, bool) {
		support := lspFacade.Support(file)
		if support.Language == nil {
			return "", false
		}
		return *support.Language, support.Available && support.Supported
	}}.Capabilities()
	for id, handler := range lspFacade.Capabilities() {
		capabilities[id] = handler
	}
	return capabilities
}

func productionFailure(message string, cause error) error {
	if cause == nil {
		cause = errors.New("unspecified failure")
	}
	slog.Error("daemon production setup failed", "operation", message, "error", cause)
	return fmt.Errorf("%s: %w", message, cause)
}

func recordCleanupFailure(runErr *error, message string, cause error) {
	if cause == nil {
		return
	}
	slog.Error("daemon resource cleanup failed", "operation", message, "error", cause)
	*runErr = errors.Join(*runErr, fmt.Errorf("%s: %w", message, cause))
}

type connectionFactory func(context.Context, daemonruntime.ControlObserver) (daemonruntime.Connection, error)

func (f connectionFactory) Connect(ctx context.Context, observer daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
	return f(ctx, observer)
}

type preparedEnvironment struct {
	config   config.DaemonConfig
	network  *transport.NetworkRuntime
	networks *networkRuntimeStore
	lsp      *lsp.PreparedGeneration
}

func (p *preparedEnvironment) Config() config.DaemonConfig { return p.config }
func (p *preparedEnvironment) Publish() (func() error, error) {
	var cleanup func() error
	var err error
	if p.network != nil {
		cleanup, err = p.networks.publish(p.network)
		if err != nil {
			return nil, err
		}
	}
	if p.lsp != nil {
		if err := p.lsp.Publish(); err != nil {
			return nil, errors.Join(err, cleanupCandidate(cleanup))
		}
	}
	return cleanup, nil
}
func (p *preparedEnvironment) Retire() error {
	var errs []error
	if p.lsp != nil {
		errs = append(errs, p.lsp.Retire())
	}
	if p.network != nil {
		errs = append(errs, p.networks.retireCandidate(p.network))
	}
	return errors.Join(errs...)
}

func cleanupCandidate(cleanup func() error) error {
	if cleanup == nil {
		return nil
	}
	return cleanup()
}

type runtimeResourceControl struct {
	runtime *daemonruntime.Runtime
}

func (c *runtimeResourceControl) RequestTicket(ctx context.Context, invocationID string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
	if c.runtime == nil {
		return nil, errors.New("resource control is unavailable")
	}
	return c.runtime.RequestTicket(ctx, invocationID, request)
}
func (c *runtimeResourceControl) Commit(ctx context.Context, invocationID, transferID, uploadID string) (*protocol.ResourceUploadTicket, error) {
	if c.runtime == nil {
		return nil, errors.New("resource control is unavailable")
	}
	return c.runtime.Commit(ctx, invocationID, transferID, uploadID)
}

type dynamicResourceUploader struct {
	networks *networkRuntimeStore
	control  transport.UploadControl
}

func (u dynamicResourceUploader) Upload(ctx context.Context, invocationID string, content daemonruntime.ResultContent) (daemonruntime.ResultContent, error) {
	network, release, err := u.networks.acquire()
	if err != nil {
		return daemonruntime.ResultContent{}, err
	}
	defer release()
	return (&transport.ResourceUploader{Control: u.control, Network: network}).Upload(ctx, invocationID, content)
}

type productionUpdateRunner struct {
	current   func() config.DaemonConfig
	processes native.UpdateSupervisor
}

func (r *productionUpdateRunner) runner() *update.InstallerRunner {
	policy, err := proxyPolicy(r.current())
	if err != nil {
		return nil
	}
	return update.NewInstallerRunner(update.InstallerRunnerOptions{HTTPClient: policy.HTTPClient()})
}
func (r *productionUpdateRunner) Configured() bool {
	runner := r.runner()
	return runner != nil && runner.Configured()
}
func (r *productionUpdateRunner) StopForUpdate(ctx context.Context) error {
	return r.processes.Suspend(ctx)
}
func (r *productionUpdateRunner) ResumeAfterFailedUpdate() { r.processes.Resume() }
func (r *productionUpdateRunner) HandleUpdate(ctx context.Context, command update.Command, applied config.DaemonConfig, report func(update.Progress)) (update.Outcome, error) {
	policy, err := proxyPolicy(applied)
	if err != nil {
		return update.Outcome{}, err
	}
	runner := update.NewInstallerRunner(update.InstallerRunnerOptions{HTTPClient: policy.HTTPClient()})
	return runner.HandleUpdate(ctx, command, applied, report)
}

func proxyPolicy(applied config.DaemonConfig) (*transport.ProxyPolicy, error) {
	proxyURL := ""
	if applied.ProxyURL != nil {
		proxyURL = *applied.ProxyURL
	}
	return transport.NewProxyPolicy(proxyURL)
}

var _ daemonruntime.ConnectionFactory = connectionFactory(nil)
var _ daemonruntime.ResourceUploader = dynamicResourceUploader{}
var _ transport.UploadControl = (*runtimeResourceControl)(nil)
