package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"google.golang.org/protobuf/proto"
)

const productionCapabilityTimeout = 10 * time.Second

func TestInstalledCodeServerBuild(t *testing.T) {
	distribution := t.TempDir()
	if _, err := installedCodeServerBuild(distribution); err == nil {
		t.Fatal("an absent code-server runtime must not produce a build")
	}
	node := "node"
	if runtime.GOOS == "windows" {
		node = "node.exe"
	}
	root := filepath.Join(distribution, "runtime", "code-server")
	for path, body := range map[string]string{
		filepath.Join("lib", node): "", filepath.Join("out", "node", "entry.js"): "",
		"package.json": `{"name":"code-server","version":"9.8.7-fixture"}`,
	} {
		path = filepath.Join(root, path)
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if got, err := installedCodeServerBuild(distribution); err != nil || got != "9.8.7-fixture" {
		t.Fatalf("installed code-server build = %q, %v", got, err)
	}
}

// TestProductionCapabilitiesConfirmExecutionExit drives every capability registered by the
// production assembly through the real runtime. A capability that never confirms its
// execution scope fails on the missing EXECUTION_EXITED frame.
func TestProductionCapabilitiesConfirmExecutionExit(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	underTest := newProductionRuntimeUnderTest(t)
	fixture := prepareProductionCapabilityFixture(t)
	arguments := productionCapabilityArguments(t, fixture)
	registered := make(map[string]bool, len(underTest.declarations))
	for _, declaration := range underTest.declarations {
		registered[declaration.ID] = true
	}
	for _, id := range []string{
		"agent.context", "host.directories",
		"fs.read", "fs.write", "fs.write.preview", "fs.edit", "fs.edit.preview", "fs.find-files", "fs.grep",
		"process.exec", "lsp.goto-definition", "lsp.workspace-symbols", "lsp.java-decompile",
	} {
		if !registered[id] {
			t.Fatalf("production capability registration is missing %s", id)
		}
	}

	for index, declaration := range underTest.declarations {
		declaration := declaration
		t.Run(declaration.ID, func(t *testing.T) {
			invocation := fmt.Sprintf("capability-exit-%03d", index)
			argumentsJSON := arguments[declaration.ID]
			if argumentsJSON == "" {
				argumentsJSON = "{}"
			}
			if declaration.ID == "process.exec" {
				requireBash(t, underTest.bash)
			}
			frames := invokeProductionCapability(t, underTest, invocation, declaration.ID, argumentsJSON)
			terminals := countInvocationFrames(frames, invocation, protocol.MessageType_COMPLETED, protocol.MessageType_FAILED, protocol.MessageType_CANCELLED)
			if terminals != 1 {
				t.Fatalf("%s terminal frames = %d, want exactly one: %v", declaration.ID, terminals, frames)
			}
			if declaration.ID == "agent.context" {
				var result *protocol.CapabilityResult
				for _, frame := range frames {
					if completed := frame.GetCompleted(); completed != nil {
						result = completed.GetResult()
					}
				}
				if result.GetError() || result.GetDetailsJson() != `{"skills":[],"rules":[]}` {
					t.Fatalf("unexpected agent.context result: %v", frames)
				}
			}
			if exits := countInvocationFrames(frames, invocation, protocol.MessageType_EXECUTION_EXITED); exits != 1 {
				t.Fatalf("%s EXECUTION_EXITED frames = %d, want exactly one: %v", declaration.ID, exits, frames)
			}
		})
	}
}

// An unknown capability or a missing glob must not become an unfiltered search.
func TestProductionFindRequiresPattern(t *testing.T) {
	underTest := newProductionRuntimeUnderTest(t)
	fixture := prepareProductionCapabilityFixture(t)
	unknown := invokeProductionCapability(t, underTest, "unknown-find", "fs.find", productionArguments(t, map[string]any{
		"path": fixture.root, "pattern": "read.txt",
	}))
	var rejection string
	for _, frame := range unknown {
		if failed := frame.GetFailed(); failed != nil {
			rejection = failed.GetMessage()
		}
	}
	if rejection != "unknown Environment capability: fs.find" || countInvocationFrames(unknown, "unknown-find", protocol.MessageType_STARTED, protocol.MessageType_COMPLETED) != 0 {
		t.Fatalf("unknown capability was not rejected before execution: %v", unknown)
	}

	for _, tc := range []struct {
		name string
		args map[string]any
		want string
	}{
		{"missing", map[string]any{}, "pattern must be a non-empty string"},
		{"empty", map[string]any{"pattern": ""}, "pattern must be a non-empty string"},
		{"explicit", map[string]any{"pattern": "./read.txt"}, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			tc.args["path"] = fixture.root
			frames := invokeProductionCapability(t, underTest, "find-"+tc.name, "fs.find-files", productionArguments(t, tc.args))
			for _, frame := range frames {
				if completed := frame.GetCompleted(); completed != nil {
					result := completed.GetResult()
					text := envelopeText(result)
					if tc.want != "" && result.GetError() && strings.Contains(text, tc.want) {
						return
					}
					if tc.want == "" && !result.GetError() && text == "read.txt" {
						return
					}
				}
			}
			t.Fatalf("unexpected find result: %v", frames)
		})
	}
}

// TestProductionCapabilitiesCancel pins the caller-cancellation contract the platform relies on
// for the two long-running production capabilities: one COMPLETED(error=true) that keeps the
// partial result, no CANCELLED terminal, and one EXECUTION_EXITED after the executor has left
// its scope.
func TestProductionCapabilitiesCancel(t *testing.T) {
	underTest := newProductionRuntimeUnderTest(t)
	root := t.TempDir()

	t.Run("process.exec", func(t *testing.T) {
		requireBash(t, underTest.bash)
		const invocation = "capability-cancel-process"
		arguments := productionArguments(t, map[string]any{
			"command": "printf started; while :; do :; done",
			"workdir": root,
		})
		invokeProductionCapabilityAsync(t, underTest, invocation, "process.exec", arguments)
		waitInvocationFrame(t, underTest, invocation, func(envelope *protocol.Envelope) bool {
			return envelope.MessageType == protocol.MessageType_PROGRESS && envelopeText(envelope.GetProgress().GetResult()) == "started"
		})
		cancelProductionInvocation(t, underTest, invocation)
		assertCancelledInvocation(t, underTest, invocation)
	})

	t.Run("fs.grep", func(t *testing.T) {
		const invocation = "capability-cancel-grep"
		// A file large enough that the content scan cannot finish before the CANCEL frame
		// queued right behind the INVOKE is processed.
		large := filepath.Join(root, "large.txt")
		if err := os.WriteFile(large, []byte(strings.Repeat("a", 64<<20)), 0o600); err != nil {
			t.Fatal(err)
		}
		arguments := productionArguments(t, map[string]any{
			"path":    root,
			"pattern": "needle-that-does-not-exist",
			"literal": true,
		})
		invokeProductionCapabilityAsync(t, underTest, invocation, "fs.grep", arguments)
		cancelProductionInvocation(t, underTest, invocation)
		assertCancelledInvocation(t, underTest, invocation)
	})
}

type productionCapabilityFixture struct {
	root         string
	readFile     string
	writeFile    string
	writePreview string
	editFile     string
	editPreview  string
	lspTarget    string
}

func prepareProductionCapabilityFixture(t *testing.T) productionCapabilityFixture {
	t.Helper()
	root := t.TempDir()
	fixture := productionCapabilityFixture{
		root:         root,
		readFile:     filepath.Join(root, "read.txt"),
		writeFile:    filepath.Join(root, "write.txt"),
		writePreview: filepath.Join(root, "write-preview.txt"),
		editFile:     filepath.Join(root, "edit.txt"),
		editPreview:  filepath.Join(root, "edit-preview.txt"),
		lspTarget:    filepath.Join(root, "target.unknown-extension"),
	}
	for path, content := range map[string]string{
		fixture.readFile:                "alpha\nbeta\n",
		fixture.editFile:                "alpha\n",
		fixture.editPreview:             "alpha\n",
		fixture.lspTarget:               "package main\n",
		filepath.Join(root, "grep.txt"): "alpha\n",
	} {
		if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return fixture
}

func productionCapabilityArguments(t *testing.T, fixture productionCapabilityFixture) map[string]string {
	t.Helper()
	return map[string]string{
		"agent.context":    productionArguments(t, map[string]any{"cwd": fixture.root, "builtinAgentsMdPaths": []string{}, "skillIds": []string{}, "useProjectSkills": false}),
		"fs.read":          productionArguments(t, map[string]any{"path": fixture.readFile}),
		"fs.write":         productionArguments(t, map[string]any{"path": fixture.writeFile, "content": "written\n"}),
		"fs.write.preview": productionArguments(t, map[string]any{"path": fixture.writePreview, "content": "preview\n"}),
		"fs.edit":          productionArguments(t, map[string]any{"path": fixture.editFile, "edits": []map[string]any{{"old_string": "alpha", "new_string": "beta"}}}),
		"fs.edit.preview":  productionArguments(t, map[string]any{"path": fixture.editPreview, "edits": []map[string]any{{"old_string": "alpha", "new_string": "beta"}}}),
		"fs.find-files":    productionArguments(t, map[string]any{"path": fixture.root, "glob": "*.txt"}),
		"fs.grep":          productionArguments(t, map[string]any{"path": fixture.root, "pattern": "alpha", "literal": true}),
		"process.exec":     productionArguments(t, map[string]any{"command": "printf production-exit", "workdir": fixture.root}),
		"lsp.goto-definition": productionArguments(t, map[string]any{
			"path": fixture.lspTarget, "line": 1,
		}),
		"lsp.workspace-symbols": productionArguments(t, map[string]any{
			"path": fixture.lspTarget, "query": "Q",
		}),
		"lsp.java-decompile": productionArguments(t, map[string]any{
			"path": fixture.lspTarget, "target": "jdt://contents/java.base/java/lang/String.class",
		}),
	}
}

func productionArguments(t *testing.T, value map[string]any) string {
	t.Helper()
	encoded, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	return string(encoded)
}

type productionRuntimeUnderTest struct {
	connection   *productionCapabilityConnection
	declarations []capability.Declaration
	dataDir      string
	bash         string
	cancel       context.CancelFunc
	exited       chan struct{}
	runErr       error
}

func newProductionRuntimeUnderTest(t *testing.T) *productionRuntimeUnderTest {
	t.Helper()
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	initial, err := config.LoadCardConfig(dataDir, distribution, e2eEnvironmentID, "https://studio.example", "studio-test-key")
	if err != nil {
		t.Fatal(err)
	}
	bash := ""
	if initial.BashExecutable != nil {
		bash = *initial.BashExecutable
	}
	var cleanupErr error
	t.Cleanup(func() {
		if cleanupErr != nil {
			t.Errorf("production runtime cleanup: %v", cleanupErr)
		}
	})
	supervisor, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := supervisor.Close(context.Background()); err != nil {
			t.Errorf("close supervisor: %v", err)
		}
	})
	networks, closeNetworks, err := startNetworks(initial, &cleanupErr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(closeNetworks)
	load := func(ctx context.Context, bash string) ([]string, error) {
		return loadLoginEnvironment(ctx, supervisor, bash)
	}
	var loginPath localAgentPath
	facade, closeLSP, err := startLanguageServers(context.Background(), &initial, supervisor, load, &loginPath, &cleanupErr, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(closeLSP)
	environmentConfig, err := startEnvironmentConfig(initial, facade, networks, load, &loginPath, &lspConfigurationState{}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(environmentConfig.Close)
	temporaryResources, err := temp.Open(dataDir, e2eEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	skills, err := skillstore.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	capabilities := productionCapabilities(facade, temporaryResources, skills)
	declarations, err := capability.Declare(capabilities)
	if err != nil {
		t.Fatal(err)
	}
	connection := newProductionCapabilityConnection()
	underTest := &productionRuntimeUnderTest{
		connection: connection, declarations: declarations, dataDir: dataDir, bash: bash,
		exited: make(chan struct{}),
	}
	runtime, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
		EnvironmentID:     e2eEnvironmentID,
		DaemonVersion:     config.DaemonVersion,
		Connections:       productionCapabilityConnectionFactory{connection: connection},
		EnvironmentConfig: environmentConfig,
		Status:            environmentConfig.StatusTracker(),
		Capabilities:      capabilities,
		Processes:         supervisor,
	})
	if err != nil {
		t.Fatal(err)
	}
	runCtx, cancel := context.WithCancel(context.Background())
	underTest.cancel = cancel
	go func() {
		underTest.runErr = runtime.Run(runCtx)
		close(underTest.exited)
	}()
	t.Cleanup(func() {
		cancel()
		select {
		case <-underTest.exited:
		case <-time.After(productionCapabilityTimeout):
			t.Errorf("runtime did not stop")
		}
		if underTest.runErr != nil {
			t.Errorf("runtime stopped with error: %v", underTest.runErr)
		}
	})
	connection.send(&protocol.Envelope{
		MessageType: protocol.MessageType_SETTINGS, EnvironmentId: proto.String(e2eEnvironmentID),
		Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}},
	})
	connection.send(&protocol.Envelope{
		MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: proto.String(e2eEnvironmentID),
		Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{
			Version: proto.Int64(1), Config: &protocol.DaemonConfiguration{},
		}},
	})
	waitProductionFrames(t, underTest, func(frames []*protocol.Envelope) bool {
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_READY {
				return true
			}
		}
		return false
	})
	return underTest
}

func requireBash(t *testing.T, bash string) {
	t.Helper()
	if bash == "" {
		t.Skip("the production process.exec capability requires bash, which is unavailable on this platform")
	}
}

func invokeProductionCapability(t *testing.T, underTest *productionRuntimeUnderTest, invocation, capabilityID, arguments string) []*protocol.Envelope {
	t.Helper()
	invokeProductionCapabilityAsync(t, underTest, invocation, capabilityID, arguments)
	waitInvocationTerminal(t, underTest, invocation)
	waitInvocationFrame(t, underTest, invocation, func(envelope *protocol.Envelope) bool {
		return envelope.MessageType == protocol.MessageType_EXECUTION_EXITED
	})
	return invocationFrames(underTest.connection.frames(), invocation)
}

func invokeProductionCapabilityAsync(t *testing.T, underTest *productionRuntimeUnderTest, invocation, capabilityID, arguments string) {
	t.Helper()
	underTest.connection.send(&protocol.Envelope{
		MessageType: protocol.MessageType_INVOKE, EnvironmentId: proto.String(e2eEnvironmentID), InvocationId: proto.String(invocation),
		Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{
			CapabilityId: proto.String(capabilityID), ArgumentsJson: proto.String(arguments),
			TimeoutMillis: proto.Int64(0), MaxOutputBytes: proto.Int64(10 << 20),
			ImageInputTier: imageTier(protocol.ImageInputTier_P720),
		}},
	})
}

func cancelProductionInvocation(t *testing.T, underTest *productionRuntimeUnderTest, invocation string) {
	t.Helper()
	underTest.connection.send(&protocol.Envelope{
		MessageType: protocol.MessageType_CANCEL, EnvironmentId: proto.String(e2eEnvironmentID), InvocationId: proto.String(invocation),
		Payload: &protocol.Envelope_Cancel{Cancel: &protocol.Cancel{}},
	})
}

func assertCancelledInvocation(t *testing.T, underTest *productionRuntimeUnderTest, invocation string) {
	t.Helper()
	waitInvocationTerminal(t, underTest, invocation)
	waitInvocationFrame(t, underTest, invocation, func(envelope *protocol.Envelope) bool {
		return envelope.MessageType == protocol.MessageType_EXECUTION_EXITED
	})
	frames := invocationFrames(underTest.connection.frames(), invocation)
	if got := countInvocationFrames(frames, invocation, protocol.MessageType_COMPLETED); got != 1 {
		t.Fatalf("COMPLETED terminals = %d, want exactly one: %v", got, frames)
	}
	if got := countInvocationFrames(frames, invocation, protocol.MessageType_CANCELLED); got != 0 {
		t.Fatalf("CANCELLED terminals = %d, want none: %v", got, frames)
	}
	for _, frame := range frames {
		if frame.MessageType == protocol.MessageType_COMPLETED && !frame.GetCompleted().GetResult().GetError() {
			t.Fatalf("COMPLETED result = %v, want error=true for a cancelled invocation", frame)
		}
	}
	if got := countInvocationFrames(frames, invocation, protocol.MessageType_EXECUTION_EXITED); got != 1 {
		t.Fatalf("EXECUTION_EXITED frames = %d, want exactly one: %v", got, frames)
	}
}

func waitInvocationTerminal(t *testing.T, underTest *productionRuntimeUnderTest, invocation string) []*protocol.Envelope {
	t.Helper()
	return waitProductionFrames(t, underTest, func(frames []*protocol.Envelope) bool {
		return countInvocationFrames(frames, invocation, protocol.MessageType_COMPLETED, protocol.MessageType_FAILED, protocol.MessageType_CANCELLED) > 0
	})
}

func waitInvocationFrame(t *testing.T, underTest *productionRuntimeUnderTest, invocation string, match func(*protocol.Envelope) bool) []*protocol.Envelope {
	t.Helper()
	return waitProductionFrames(t, underTest, func(frames []*protocol.Envelope) bool {
		for _, frame := range invocationFrames(frames, invocation) {
			if match(frame) {
				return true
			}
		}
		return false
	})
}

func waitProductionFrames(t *testing.T, underTest *productionRuntimeUnderTest, predicate func([]*protocol.Envelope) bool) []*protocol.Envelope {
	t.Helper()
	deadline := time.NewTimer(productionCapabilityTimeout)
	defer deadline.Stop()
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	for {
		frames := underTest.connection.frames()
		if predicate(frames) {
			return frames
		}
		select {
		case <-underTest.exited:
			t.Fatalf("runtime stopped before the expected frame: %v", underTest.runErr)
		case <-deadline.C:
			t.Fatalf("timed out waiting for the expected frame; frames: %v", frames)
		case <-ticker.C:
		}
	}
}

func invocationFrames(frames []*protocol.Envelope, invocation string) []*protocol.Envelope {
	var matched []*protocol.Envelope
	for _, frame := range frames {
		if frame.GetInvocationId() == invocation {
			matched = append(matched, frame)
		}
	}
	return matched
}

func countInvocationFrames(frames []*protocol.Envelope, invocation string, types ...protocol.MessageType) int {
	count := 0
	for _, frame := range invocationFrames(frames, invocation) {
		for _, messageType := range types {
			if frame.MessageType == messageType {
				count++
				break
			}
		}
	}
	return count
}

func envelopeText(result *protocol.CapabilityResult) string {
	if result == nil {
		return ""
	}
	var text strings.Builder
	for _, content := range result.GetContents() {
		if value := content.GetText(); value != nil {
			text.WriteString(value.GetText())
		}
	}
	return text.String()
}

type productionCapabilityConnectionFactory struct {
	connection *productionCapabilityConnection
}

func (f productionCapabilityConnectionFactory) Connect(context.Context, daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
	return f.connection, nil
}

type productionCapabilityConnection struct {
	management chan *protocol.Envelope
	business   chan *protocol.Envelope
	mu         sync.Mutex
	out        []*protocol.Envelope
	closed     chan struct{}
	once       sync.Once
	negotiated chan struct{}
}

func newProductionCapabilityConnection() *productionCapabilityConnection {
	negotiated := make(chan struct{})
	close(negotiated)
	connection := &productionCapabilityConnection{
		management: make(chan *protocol.Envelope, 16), business: make(chan *protocol.Envelope, 16),
		closed: make(chan struct{}), negotiated: negotiated,
	}
	return connection
}

func (c *productionCapabilityConnection) send(envelope *protocol.Envelope) {
	lane := c.business
	if envelope != nil && isProductionManagementMessage(envelope.MessageType) {
		lane = c.management
	}
	lane <- envelope
}

func isProductionManagementMessage(kind protocol.MessageType) bool {
	switch kind {
	case protocol.MessageType_SETTINGS, protocol.MessageType_READY, protocol.MessageType_HEARTBEAT,
		protocol.MessageType_RUNTIME_STATUS, protocol.MessageType_ENVIRONMENT_CONFIG, protocol.MessageType_UPDATE,
		protocol.MessageType_UPDATE_RESULT, protocol.MessageType_ERROR,
		protocol.MessageType_P2P_SIGNAL, protocol.MessageType_GRANT_UPDATE, protocol.MessageType_GRANT_ACK:
		return true
	default:
		return false
	}
}

func (c *productionCapabilityConnection) receive(ctx context.Context, lane <-chan *protocol.Envelope) (*protocol.Envelope, error) {
	select {
	case envelope := <-lane:
		return envelope, nil
	case <-c.closed:
		return nil, os.ErrClosed
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *productionCapabilityConnection) ReceiveManagement(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.management)
}
func (c *productionCapabilityConnection) ReceiveBusiness(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.business)
}
func (c *productionCapabilityConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case envelope := <-c.management:
		return envelope, nil
	case envelope := <-c.business:
		return envelope, nil
	case <-c.closed:
		return nil, os.ErrClosed
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *productionCapabilityConnection) Negotiated() <-chan struct{}   { return c.negotiated }
func (c *productionCapabilityConnection) CapabilityEnabled(string) bool { return true }
func (c *productionCapabilityConnection) sendOutbound(_ context.Context, envelope *protocol.Envelope) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.out = append(c.out, envelope)
	return nil
}
func (c *productionCapabilityConnection) SendManagement(ctx context.Context, envelope *protocol.Envelope) error {
	return c.sendOutbound(ctx, envelope)
}
func (c *productionCapabilityConnection) SendBusiness(ctx context.Context, envelope *protocol.Envelope) error {
	return c.sendOutbound(ctx, envelope)
}

func (c *productionCapabilityConnection) Close() error {
	c.once.Do(func() { close(c.closed) })
	return nil
}

func (c *productionCapabilityConnection) frames() []*protocol.Envelope {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]*protocol.Envelope(nil), c.out...)
}
