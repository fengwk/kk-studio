package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/capability"
	"github.com/fengwk/kk-studio/daemon/internal/coding"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/hostmcp"
	"github.com/fengwk/kk-studio/daemon/internal/ide"
	"github.com/fengwk/kk-studio/daemon/internal/localagent"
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
	updateRunner        update.Runner
	token               string
	studioKey           string
	studioOrigin        string
	executionRegistry   *executionipc.Registry
	executionIPCAddress string
	executionForwarder  *executionForwarder
	cliExecutable       string
}

func (r productionRuntime) run(ctx context.Context, initial config.DaemonConfig, startSupervision func(*error) (native.UpdateSupervisor, func(), error)) (runErr error) {
	if _, err := config.ReleaseKey(runtime.GOOS, runtime.GOARCH); err != nil {
		return productionFailure("daemon platform is unsupported", err)
	}
	// The caller holds the card lock until every service below has stopped.
	if hasPossibleIDEOrphan(initial.DataDir) {
		slog.Info("Possible IDE orphan descriptors retained", "resource", "ide/views", "reason", "previous process exit and draft safety are not proven")
	}
	temporaryResources, err := temp.Open(initial.DataDir, initial.EnvironmentID)
	if err != nil {
		return productionFailure("temporary resource storage is unavailable", err)
	}
	cleanupCtx, stopTempCleanup := context.WithCancel(ctx)
	tempDone := make(chan struct{})
	cleanupStarted := false
	defer func() {
		stopTempCleanup()
		if cleanupStarted {
			<-tempDone
		}
	}()
	processes, cleanupProcesses, err := startSupervision(&runErr)
	if err != nil {
		return err
	}
	var localTurns *localagent.Service
	defer func() {
		if localTurns != nil {
			localTurns.StopAdmission()
		}
		cleanupProcesses()
		if localTurns != nil {
			localTurns.Wait()
		}
	}()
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
	var loginPath localAgentPath
	lspFacade, cleanupLSP, err := startLanguageServers(ctx, &initial, processes, loadLogin, &loginPath, &runErr)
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
	mcpServers := hostmcp.New(ctx, networks)
	defer mcpServers.Close()
	environmentConfig, err := startEnvironmentConfig(initial, lspFacade, networks, loadLogin, &loginPath, mcpServers.Publish)
	if err != nil {
		return err
	}
	localTurns, err = r.startLocalTurns(cleanupCtx, initial, processes, temporaryResources, environmentConfig.Current, &loginPath)
	if err != nil {
		return productionFailure("local turn journal is unavailable", err)
	}
	go func() {
		defer close(tempDone)
		temporaryResources.RunCleanup(cleanupCtx)
	}()
	cleanupStarted = true
	core, resourceControl, err := r.assembleRuntime(initial, productionAssembly{
		processes:          processes,
		networks:           networks,
		temporaryResources: temporaryResources,
		instanceID:         instanceID,
		lspFacade:          lspFacade,
		ideService:         ideService,
		environmentConfig:  environmentConfig,
		localTurns:         localTurns,
	})
	if err != nil {
		return err
	}
	resourceControl.runtime = core
	r.attachExecutionTools(core, networks, mcpServers, temporaryResources, initial.EnvironmentID)
	if err := core.Run(ctx); err != nil {
		return productionFailure("daemon runtime execution failed", err)
	}
	return nil
}

func (r productionRuntime) attachExecutionTools(core *daemonruntime.Runtime, networks *networkRuntimeStore, mcpServers *hostmcp.Manager, storage *temp.Manager, environmentID string) {
	mcpServers.SetAuthority(func() hostmcp.AuthorityStatus {
		status := core.AuthorityStatus()
		return hostmcp.AuthorityStatus{Ready: status.Ready, DisconnectedAt: status.DisconnectedAt, Epoch: status.Epoch, Changed: status.Changed}
	})
	if r.executionForwarder == nil {
		return
	}
	tools := executionTools(core.ForwardExecution, core.ForwardPluginTransfer, networks, mcpServers, storage)
	r.executionForwarder.attach(withDaemonCopy(tools, core, environmentID), daemonExec(core))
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

func startLanguageServers(ctx context.Context, initial *config.DaemonConfig, processes native.Supervisor, load loginEnvironmentLoader, loginPath *localAgentPath, runErr *error) (*lsp.Facade, func(), error) {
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
	loginPath.publish(lsp.ResolverOptionsForEnvironment(environment).Path)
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

func startEnvironmentConfig(initial config.DaemonConfig, lspFacade *lsp.Facade, networks *networkRuntimeStore, load loginEnvironmentLoader, loginPath *localAgentPath, publishMCP func([]*protocol.McpServer)) (*daemonruntime.EnvironmentConfigRuntime, error) {
	status := daemonruntime.NewStatusTracker()
	environmentConfig, err := daemonruntime.NewEnvironmentConfigRuntime(daemonruntime.EnvironmentConfigOptions{
		Initial:    initial,
		Status:     status,
		Prepare:    prepareProductionEnvironment(lspFacade, networks, load, loginPath),
		PublishMCP: publishMCP,
		Report:     func(err error) { slog.Error("environment configuration could not be applied", "error", err) },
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
	localTurns         *localagent.Service
}

// assembleRuntime wires the started services into the runtime session, sharing the environment
// config runtime's status tracker so both observe the same published configuration.
func (r productionRuntime) assembleRuntime(initial config.DaemonConfig, assembly productionAssembly) (*daemonruntime.Runtime, *runtimeResourceControl, error) {
	hostInfo, err := daemonruntime.DetectHostInfo()
	if err != nil {
		return nil, nil, productionFailure("daemon host facts are unavailable", err)
	}
	environmentConfig := assembly.environmentConfig
	execTarget := transport.NewExecTarget(assembly.processes)
	declarations, err := capability.Declare(productionCapabilities(assembly.lspFacade, assembly.temporaryResources))
	if err != nil {
		return nil, nil, productionFailure("daemon capability declarations are incomplete", err)
	}
	capabilities := make(map[string]daemonruntime.CapabilityExecutor, len(declarations))
	catalog := make([]*protocol.CapabilityDescriptor, 0, len(declarations)+6)
	for _, declaration := range declarations {
		capabilities[declaration.ID] = declaration.Execute
		catalog = append(catalog, &protocol.CapabilityDescriptor{Name: declaration.ID, Version: 1})
	}
	for _, name := range []string{"file", "exec", "local-agent", "lsp", "mcp"} {
		catalog = append(catalog, &protocol.CapabilityDescriptor{Name: name, Version: 1})
	}
	if build, err := installedCodeServerBuild(initial.DistributionDir); err == nil {
		catalog = append(catalog, &protocol.CapabilityDescriptor{Name: "ide", Version: 1, RuntimeBuild: &build})
	} else {
		slog.Debug("managed IDE unavailable for capability negotiation", "error", err)
	}
	connections := connectionFactory(func(ctx context.Context, observer daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
		return transport.Dial(ctx, transport.DialConfig{
			Applied: environmentConfig.Current(), Origin: r.studioOrigin, InstanceID: assembly.instanceID,
			Token: r.token, StudioPublicKey: r.studioKey,
			Observer: observer, Resolver: assembly.ideService, Temp: assembly.temporaryResources, LocalTurns: assembly.localTurns,
			Exec: execTarget, Capabilities: catalog,
		})
	})
	resourceControl := &runtimeResourceControl{}
	updateRunner := r.updateRunner
	if updateRunner == nil {
		updateRunner = &productionUpdateRunner{current: environmentConfig.Current, processes: assembly.processes}
	}
	core, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
		EnvironmentID: initial.EnvironmentID,
		DaemonVersion: config.DaemonVersion,
		Connections:   connections,
		OnReadySent:   sync.OnceFunc(func() { confirmPendingInstall(initial.DataDir) }),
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
		ExecutionRegistry:     r.executionRegistry,
		ExecutionIPCAddress:   r.executionIPCAddress,
		CLIExecutable:         r.cliExecutable,
		ReportError:           func(err error) { slog.Error("daemon runtime operation failed", "error", err) },
	})
	if err != nil {
		return nil, nil, productionFailure("daemon runtime could not be initialized", err)
	}
	return core, resourceControl, nil
}

// installedCodeServerBuild identifies the actual runtime selected by the managed launcher.
func installedCodeServerBuild(distributionDir string) (string, error) {
	launch, err := ide.ResolveCodeServerLaunch(distributionDir)
	if err != nil {
		return "", err
	}
	body, err := os.ReadFile(filepath.Join(filepath.Dir(launch.Executable), "..", "package.json"))
	if err != nil {
		return "", err
	}
	var manifest struct{ Version string }
	if err := json.Unmarshal(body, &manifest); err != nil {
		return "", err
	}
	if version := strings.TrimSpace(manifest.Version); version != "" {
		return version, nil
	}
	return "", errors.New("managed code-server package has no version")
}

// The install lock owner arms its private staging directory after the old process exits.
// A normal start has no pending receipt; it does not create files or directories.
func confirmPendingInstall(dataDir string) {
	root, err := os.OpenRoot(dataDir)
	if err == nil {
		defer root.Close()
		err = root.Rename(".work/awaiting-ready", ".work/ready")
	}
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		slog.Error("could not confirm Environment installation", "error", err)
	}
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
	config           config.DaemonConfig
	network          *transport.NetworkRuntime
	networks         *networkRuntimeStore
	lsp              *lsp.PreparedGeneration
	publishLoginPath func()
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
	if p.publishLoginPath != nil {
		p.publishLoginPath()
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
