package fun.fengwk.kkstudio.web;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest.Execution;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityFailedException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.execution.RemoteExitReconciler;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecOutcome;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.store.EnvOperationExitQueries;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.studio.ChatSpaceDirectory;
import fun.fengwk.kkstudio.studio.ChatSpaceService;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.environment.LspInteropFixture;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Exercises scoped env commands through the real CLI, native process.exec, Studio, and Daemons. */
@Import({
  EnvironmentExecProcessIntegrationTest.HookConfiguration.class,
  RealResourceDownloadScenario.class,
  WebStorageS3TestConfiguration.class
})
class EnvironmentExecProcessIntegrationTest extends WebPostgresTestSupport {

  private static final Long ADMIN_ID = 1L;
  private static final String PASSWORD = "kkstudio";

  @LocalServerPort private int port;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private EnvironmentExecTestHooks hooks;
  @Autowired private SkillRelay skills;
  @Autowired private EnvironmentHostQueries hosts;
  @MockitoSpyBean private ExecutionOperations executionOperations;
  @MockitoSpyBean private RelayGrants relayGrants;
  @Autowired private HarnessStore store;
  @Autowired private HarnessRuntime runtime;
  @Autowired private ShellJobProcessor shellJobProcessor;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private EnvironmentCapabilityTransport capabilityTransport;
  @Autowired private ExecutionExitConfirmer exitConfirmer;
  @Autowired private PostgresqlEnvOperationLedger envOperationLedger;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID nodeInstanceId;

  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceDirectory directory;
  @Autowired private StudioAccountService accounts;
  @Autowired private JsonMapper mapper;
  @Autowired private StudioNoiseKeys studioIdentity;

  @TestConfiguration(proxyBeanMethods = false)
  static class HookConfiguration {
    @Bean
    static EnvironmentExecTestHooks environmentExecTestHooks() {
      return new EnvironmentExecTestHooks();
    }
  }

  @AfterEach
  void disarmHooks() {
    hooks.disarm();
  }

  @Test
  void realCliListsAndCallsConfiguredMcpTools(@TempDir Path temp) throws Exception {
    new RealMcpScenario(accounts, chatSpaces).run(temp, this, this::createWorkflowAgent);
  }

  @Test
  void realCliDeliversPublicThreadCommandsWithinSourceAuthority(@TempDir Path temp)
      throws Exception {
    new RealThreadDeliveryScenario(this, accounts, chatSpaces, jdbc, store, threadProcessor, mapper)
        .run(temp);
  }

  @Test
  void durableShellJobsUseRealDaemonResultsCancellationReattachAndAdmission(@TempDir Path temp)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    var admin = accounts.login("kkstudio", PASSWORD);
    var environment = createEnvironment(http, studio, admin.token(), "shell-jobs");
    Long space = chatSpaces.create(ADMIN_ID, "shell-jobs").id();
    Path binary = DaemonBinary.build(DaemonBinary.repositoryRoot(), temp.resolve("kk-cli"));
    Path workdir = Files.createDirectory(temp.resolve("workspace"));
    Path cards = temp.resolve("cards");
    bind(http, studio, admin.token(), environment, binary, cards, workdir);
    var disconnect = new AtomicReference<Runnable>();
    hooks.onAdmission.set((registration, close) -> disconnect.set(close));
    try (var daemon = startDaemon(binary, environment, cards, workdir)) {
      awaitReady(environment.id());
      Seed seed = seedRunningShell(environment.id().value(), space, workdir.toString());
      Long success = startShellJob(seed, environment.id(), "printf shell-job-output", 30);
      JobReceipt succeeded = awaitReceipt(success, JobStatus.COMPLETED);
      assertTrue(succeeded.report().contains("shell-job-output"), succeeded.toString());
      assertNull(succeeded.error());
      Long failed = startShellJob(seed, environment.id(), "echo before-failure; exit 7", 30);
      JobReceipt failure = awaitReceipt(failed, JobStatus.FAILED);
      // Daemon maps code=FAILED results to FAILED frames, preserving text rather than details.
      assertTrue(failure.error().contains("before-failure"), failure.toString());
      assertTrue(failure.error().contains("[Command exited with code 7.]"), failure.toString());
      Long timeout = startShellJob(seed, environment.id(), "sleep 30", 1);
      awaitReceipt(timeout, JobStatus.TIMED_OUT);
      Path childFile = workdir.resolve("child.pid");
      Seed stoppedSeed =
          seedRunningShell(
              environment.id().value(),
              chatSpaces.create(ADMIN_ID, "stopped-shell").id(),
              workdir.toString());
      Long cancelled =
          startShellJob(stoppedSeed, environment.id(), "sleep 45 & echo $! > child.pid; wait", 30);
      awaitMarker(childFile);
      long child = Long.parseLong(Files.readString(childFile).trim());
      try {
        runtime.stopRoot(stoppedSeed.threadId());
        awaitReceipt(cancelled, JobStatus.CANCELLED);
        assertEventually(
            () -> ProcessHandle.of(child).map(p -> !p.isAlive()).orElse(true),
            "child process survived cancellation");
      } finally {
        ProcessHandle.of(child)
            .filter(ProcessHandle::isAlive)
            .ifPresent(ProcessHandle::destroyForcibly);
      }
      Path started = workdir.resolve("reconnect-starts");
      Path release = workdir.resolve("reconnect-release");
      Long reconnect =
          startShellJob(
              seed, environment.id(), gatedCommand(started, release, "reattached-output"), 30);
      try {
        awaitMarker(started);
        var priorConnection = daemonServer.routeGeneration(environment.id()).orElseThrow();
        disconnect.get().run();
        assertEventually(
            () ->
                daemonServer
                    .routeGeneration(environment.id())
                    .filter(identity -> !identity.equals(priorConnection))
                    .isPresent(),
            "daemon did not reconnect");
        awaitReady(environment.id());
      } finally {
        Files.createFile(release);
      }
      assertTrue(
          awaitReceipt(reconnect, JobStatus.COMPLETED).report().contains("reattached-output"));
      assertEquals("x", Files.readString(started));
      var handles = new ArrayList<EnvironmentCapabilityExecutionHandle>();
      var terminals = new CountDownLatch(64);
      try {
        for (int i = 0; i < 64; i++) {
          Long executionId = nextId();
          handles.add(
              capabilityTransport.invoke(
                  environment.id(),
                  new EnvironmentCapabilityExecutionRequest(
                      EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                      new EnvironmentCapabilityCall(
                          executionId.toString(),
                          mapper.writeValueAsString(
                              Map.of(
                                  "command",
                                  "touch slot-" + i + "; sleep 40",
                                  "workdir",
                                  workdir.toString()))),
                      Duration.ofSeconds(45),
                      new Execution(executionId, seed.controlId(), seed.cwd())),
                  new EnvironmentCapabilityExecutionListener() {
                    public void onComplete(EnvironmentCapabilityResult value) {
                      terminals.countDown();
                    }

                    public void onError(Throwable error) {
                      terminals.countDown();
                    }

                    public void onExitConfirmed() {}
                  }));
          awaitMarker(workdir.resolve("slot-" + i));
        }
        Long busy = startShellJob(seed, environment.id(), "printf must-not-run", 20);
        JobReceipt refused = awaitReceipt(busy, JobStatus.FAILED);
        assertTrue(
            refused.error().contains("too many concurrent capability invocations"),
            refused.toString());
      } finally {
        handles.forEach(EnvironmentCapabilityExecutionHandle::cancel);
        assertTrue(
            terminals.await(15, TimeUnit.SECONDS), "capacity probe processes did not finish");
      }
    }
  }

  @Test
  void shellJobReclaimsOnSameDaemonBeforeAndAfterRemoteCompletion(@TempDir Path temp)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    var admin = accounts.login("kkstudio", PASSWORD);
    var environment = createEnvironment(http, studio, admin.token(), "shell-reclaim");
    Long space = chatSpaces.create(ADMIN_ID, "shell-reclaim").id();
    Path binary = DaemonBinary.build(DaemonBinary.repositoryRoot(), temp.resolve("kk-cli"));
    Path workdir = Files.createDirectory(temp.resolve("workspace"));
    Path cards = temp.resolve("cards");
    bind(http, studio, admin.token(), environment, binary, cards, workdir);
    try (var daemon = startDaemon(binary, environment, cards, workdir)) {
      awaitReady(environment.id());
      var route = daemonServer.routeGeneration(environment.id()).orElseThrow();
      Seed seed = seedRunningShell(environment.id().value(), space, workdir.toString());
      for (String phase : List.of("running", "completed")) {
        Path started = workdir.resolve(phase + "-starts");
        Path release = workdir.resolve(phase + "-release");
        Long job =
            startShellJob(
                seed, environment.id(), gatedCommand(started, release, "recovered-output"), 45);
        awaitMarker(started);
        assertEquals(
            1,
            jdbc.update(
                "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_kind = 'JOB' and target_id = ?",
                job));
        var replacement = claimShellJob();
        assertEquals(job, replacement.target().id());
        if (phase.equals("completed")) {
          Files.createFile(release);
          assertEventually(
              () -> daemonServer.activeInvocationCount(environment.id()) == 0,
              "old transport did not receive the terminal frame");
          assertTrue(receipt(job).isEmpty());
        }
        assertEquals(ProcessResult.STARTED, shellJobProcessor.process(replacement));
        if (phase.equals("running")) {
          Files.createFile(release);
        }
        assertTrue(awaitReceipt(job, JobStatus.COMPLETED).report().contains("recovered-output"));
        assertEventually(
            () ->
                store.transaction(tx -> tx.exits().find(job).orElseThrow().state())
                    == ExecutionExitState.REMOTE_ACKNOWLEDGED,
            "exit proof was not delivered to the new claim");
        assertEquals("x", Files.readString(started));
        assertEquals(route, daemonServer.routeGeneration(environment.id()).orElseThrow());
      }
    }
  }

  private Long startShellJob(Seed seed, EnvironmentId environment, String command, int seconds) {
    Long id =
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              Long start =
                  jdbc.queryForObject(
                      "select id from harness_entry where session_id = ? and kind = 'TURN_START'",
                      Long.class,
                      seed.sessionId());
              Long jobId = tx.nextId();
              var now = tx.now();
              StoreTestSupport.registerShellJob(
                  tx,
                  new ShellJob(
                      jobId,
                      seed.threadId(),
                      start,
                      environment,
                      jobId.toString(),
                      "integration",
                      mapper.writeValueAsString(Map.of("command", command, "workdir", seed.cwd())),
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      now,
                      now,
                      null,
                      null,
                      now.plusSeconds(seconds)));
              return jobId;
            });
    var claim = claimShellJob();
    assertEquals(id, claim.target().id());
    shellJobProcessor.process(claim);
    return id;
  }

  private ClaimedWork claimShellJob() {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(
                    WorkTargetType.JOB, UUID.randomUUID(), Duration.ofSeconds(30), nodeInstanceId)
                .orElseThrow());
  }

  /** 任务行在回执投递且退出确认后删除，因此终态只从所属线程的回执读取。 */
  private JobReceipt awaitReceipt(Long id, JobStatus status) throws Exception {
    assertEventually(() -> receipt(id).isPresent(), "shell job did not deliver its result");
    JobReceipt receipt = receipt(id).orElseThrow();
    assertEquals(id.toString(), receipt.jobId());
    assertEquals(JobSource.KK, receipt.source());
    assertEquals(status, receipt.status(), receipt.toString());
    return receipt;
  }

  private Optional<JobReceipt> receipt(Long id) {
    return jdbc
        .queryForList(
            """
            select (case when c.applied_entry_id is null then c.payload else e.payload end) ->> 'job'
            from harness_thread_command c
            left join harness_entry e on e.id = c.applied_entry_id
            where c.key_kind = 'JOB_RESULT' and c.idempotency_key = ? and c.kind = 'NOTIFICATION'
            """,
            String.class,
            CommandKeyKind.JOB_RESULT.forInvocation(id))
        .stream()
        .findFirst()
        .map(json -> mapper.readValue(json, JobReceipt.class));
  }

  @Test
  void deletingArchivedRemoteExitEnvironmentPreservesUnconfirmedEvidenceForSourceAbandonment(
      @TempDir Path temp) throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    StudioAccountService.Login admin = accounts.login("kkstudio", PASSWORD);
    Environment source = createEnvironment(http, studio, admin.token(), "exit-retention-source");
    Environment evidence =
        createEnvironment(http, studio, admin.token(), "exit-retention-evidence");
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            Long.class,
            ADMIN_ID);
    Long space = chatSpaces.create(ADMIN_ID, "exit-retention-" + UUID.randomUUID()).id();

    Path binary =
        DaemonBinary.build(
            DaemonBinary.repositoryRoot(), temp.resolve("kk-cli" + (isWindows() ? ".exe" : "")));
    Path sourceWorkdir = Files.createDirectory(temp.resolve("source-workspace"));
    Path cardRoot = temp.resolve("cards");
    bind(http, studio, admin.token(), source, binary, cardRoot, sourceWorkdir);

    try (DaemonProcess sourceDaemon = startDaemon(binary, source, cardRoot, sourceWorkdir)) {
      awaitReady(source.id());
      var sessionRequest =
          HttpRequest.newBuilder(studio.resolve("/api/chat-spaces/" + space + "/sessions"))
              .header("Origin", studio.toString())
              .header("Cookie", StudioBrowserSession.COOKIE + "=" + admin.token())
              .header("Content-Type", "application/json")
              .header("Idempotency-Key", UUID.randomUUID().toString())
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      mapper.writeValueAsString(
                          Map.of(
                              "title",
                              "Exit retention",
                              "environmentId",
                              source.id().toString(),
                              "cwd",
                              sourceWorkdir.toString(),
                              "workspaceMode",
                              "EXISTING",
                              "agentId",
                              agentId.toString(),
                              "contents",
                              List.of(
                                  Map.of(
                                      "type", "TEXT", "text", "Keep this accepted turn open."))))));
      HttpRequest createSession = sessionRequest.build();
      HttpResponse<String> sessionResponse =
          http.send(createSession, HttpResponse.BodyHandlers.ofString());
      assertEquals(200, sessionResponse.statusCode(), sessionResponse.body());
      var sessionJson = mapper.readTree(sessionResponse.body());
      Long sessionId = responseId(sessionJson, "sessionId");
      Long threadId = responseId(sessionJson, "threadId");
      var replay = http.send(createSession, HttpResponse.BodyHandlers.ofString());
      assertEquals(200, replay.statusCode(), replay.body());
      assertEquals(sessionJson, mapper.readTree(replay.body()));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from harness_thread_command where thread_id = ? and kind = 'USER_MESSAGE'",
              Integer.class,
              threadId));

      UUID sourceNode =
          jdbc.queryForObject(
              "select cluster_node_id from environment_connection where environment_id = ?",
              UUID.class,
              source.id().value());
      UUID workLease = UUID.randomUUID();
      var threadClaim =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD, workLease, Duration.ofMinutes(5), sourceNode))
              .orElseThrow();
      assertEquals(threadId, threadClaim.target().id());
      assertEquals(ThreadProcessResult.COMPLETED, threadProcessor.process(threadClaim));

      Long turnStartEntryId =
          store.readSnapshot(
              tx ->
                  tx.entries().loadPageBySession(sessionId, null, 1000).stream()
                      .filter(
                          entry ->
                              entry.payload() instanceof TurnStartPayload start
                                  && threadId.equals(start.ownerThreadId()))
                      .map(Entry::id)
                      .findFirst()
                      .orElseThrow());
      var acceptedIdentity =
          store.readSnapshot(
              tx ->
                  ((TurnStartPayload) tx.entries().find(turnStartEntryId).orElseThrow().payload())
                      .identity());
      assertEquals(ADMIN_ID, acceptedIdentity.actorId());
      assertEquals(space, acceptedIdentity.spaceId());
      assertEquals(source.id().value(), acceptedIdentity.placement().environmentId());

      Long invocationId = nextId();
      Long parentExecutionId = nextId();
      Long remoteExecutionId = nextId();
      UUID ownerLease = UUID.randomUUID();
      store.transaction(
          tx -> {
            tx.threads().lock(threadId).orElseThrow();
            ExecutionExitLedger.register(
                tx,
                parentExecutionId,
                threadId,
                invocationId,
                1,
                ownerLease,
                ExecutionExitKind.TOOL,
                null,
                null,
                turnStartEntryId);
            ExecutionExitLedger.register(
                tx,
                remoteExecutionId,
                threadId,
                invocationId,
                1,
                ownerLease,
                ExecutionExitKind.REMOTE,
                parentExecutionId,
                evidence.id());
            return null;
          });
      var remoteExit = store.readSnapshot(tx -> tx.exits().find(remoteExecutionId).orElseThrow());
      assertEquals(ExecutionExitState.UNCONFIRMED, remoteExit.state());
      assertEquals(evidence.id().value(), remoteExit.environmentId().value());
      assertEquals(turnStartEntryId, remoteExit.turnStartEntryId());

      runtime.stopTurn(
          TurnControlCommands.stop(
              runtime,
              new StopCommand(
                  threadId,
                  UUID.randomUUID(),
                  store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().version()))));
      HttpResponse<String> deleted =
          http.send(
              HttpRequest.newBuilder(
                      studio.resolve(
                          "/api/platform/environments/"
                              + evidence.id()
                              + "?expectedVersion="
                              + evidence.version()))
                  .header("Origin", studio.toString())
                  .header("Cookie", StudioBrowserSession.COOKIE + "=" + admin.token())
                  .DELETE()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(204, deleted.statusCode(), deleted.body());
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from environment where id = ? and deleted_at is null",
              Integer.class,
              evidence.id().value()));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from environment where id = ? and deleted_at is not null",
              Integer.class,
              evidence.id().value()));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from environment where id = ? and deleted_at is null",
              Integer.class,
              source.id().value()));
      assertEquals(
          ExecutionExitState.UNCONFIRMED,
          store.readSnapshot(tx -> tx.exits().find(remoteExecutionId).orElseThrow().state()));

      var environmentOperations =
          new EnvOperationExitQueries(
              nodeInstanceId, envOperationLedger, daemonServer, Runnable::run);
      RemoteExitReconciler reconciler =
          new RemoteExitReconciler(
              store, capabilityTransport, exitConfirmer, Runnable::run, environmentOperations);
      assertDoesNotThrow(() -> environmentOperations.reconcile(evidence.id()));
      assertDoesNotThrow(() -> reconciler.onEnvironmentReady(evidence.id()));
      assertEquals(
          ExecutionExitState.UNCONFIRMED,
          store.readSnapshot(tx -> tx.exits().find(remoteExecutionId).orElseThrow().state()));

      long expectedVersion =
          store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().version());
      HttpResponse<String> abandoned =
          http.send(
              HttpRequest.newBuilder(
                      studio.resolve(
                          "/api/harness/threads/"
                              + threadId
                              + "/executions/"
                              + remoteExecutionId
                              + "/abandon"))
                  .header("Origin", studio.toString())
                  .header("Cookie", StudioBrowserSession.COOKIE + "=" + admin.token())
                  .header("Content-Type", "application/json")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          mapper.writeValueAsString(Map.of("expectedVersion", expectedVersion))))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, abandoned.statusCode(), abandoned.body());
      assertEquals(
          ExecutionExitState.ABANDONED,
          store.readSnapshot(tx -> tx.exits().find(remoteExecutionId).orElseThrow().state()));
    }
  }

  @Test
  void realCliExecStreamsAndRejectsCrossSpaceAndInactiveExecution(@TempDir Path temp)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    StudioAccountService.Login admin = accounts.login("kkstudio", PASSWORD);
    accounts.create("env-exec-outsider", PASSWORD, StudioRole.USER);
    StudioAccountService.Login outsiderLogin = accounts.login("env-exec-outsider", PASSWORD);

    Environment fixtureSource = createEnvironment(http, studio, admin.token(), "env-exec-source");
    Environment fixtureTarget = createEnvironment(http, studio, admin.token(), "env-exec-target");
    Environment crossSpaceTarget =
        createEnvironment(http, studio, outsiderLogin.token(), "env-exec-private-target");

    Path binary =
        DaemonBinary.build(
            DaemonBinary.repositoryRoot(), temp.resolve("kk-cli" + (isWindows() ? ".exe" : "")));
    Path sourceWorkdir = Files.createDirectory(temp.resolve("source-workspace"));
    Path targetWorkdir = Files.createDirectory(temp.resolve("target-workspace"));
    Path crossSpaceWorkdir = Files.createDirectory(temp.resolve("private-workspace"));
    Path cardRoot = temp.resolve("cards");
    bind(http, studio, admin.token(), fixtureSource, binary, cardRoot, sourceWorkdir);
    bind(http, studio, admin.token(), fixtureTarget, binary, cardRoot, targetWorkdir);
    bind(
        http, studio, outsiderLogin.token(), crossSpaceTarget, binary, cardRoot, crossSpaceWorkdir);

    var targetDisconnect = new AtomicReference<Runnable>();
    assertSame(hooks.daemonServer(), daemonServer);
    hooks.onAdmission.set(
        (registration, closeTransport) -> {
          if (fixtureTarget.id().equals(registration.environmentId())) {
            targetDisconnect.set(closeTransport);
          }
        });
    var relayOpens = new ConcurrentLinkedQueue<RelayOpen>();
    hooks.openRelay.set(
        call -> {
          Daemon target = call.getArgument(0);
          Object stream = call.callRealMethod();
          if (fixtureTarget.id().value().equals(target.environmentId())) {
            relayOpens.add(new RelayOpen(target.environmentId()));
          }
          return stream;
        });

    try (DaemonProcess source = startDaemon(binary, fixtureSource, cardRoot, sourceWorkdir);
        DaemonProcess target = startDaemon(binary, fixtureTarget, cardRoot, targetWorkdir);
        DaemonProcess privateTarget =
            startDaemon(binary, crossSpaceTarget, cardRoot, crossSpaceWorkdir)) {
      awaitReady(fixtureSource.id());
      awaitReady(fixtureTarget.id());
      awaitReady(crossSpaceTarget.id());

      skills.installed(hosts.ready(fixtureTarget.id()).orElseThrow());
      assertTrue(relayOpens.isEmpty(), "skill listing must not count as an exec relay");
      assertEquals(
          1,
          jdbc.update(
              "update agent set cli_permissions='{READ,COLLABORATE}' where id=?",
              defaultAgentId()));
      Long space = chatSpaces.create(ADMIN_ID, "env-exec-" + UUID.randomUUID()).id();
      Seed seed = seedRunningShell(fixtureSource.id().value(), space, sourceWorkdir.toString());
      claimToolWork(seed, fixtureSource.id().value());

      var preStartReplies = new ConcurrentLinkedQueue<ReceiptReply>();
      captureReceiptReplies(fixtureTarget.id(), preStartReplies);
      var receiptReconciliationRan = new AtomicBoolean();
      // Reconcile the registered operation before the first real exec grant is issued.
      doAnswer(
              call -> {
                Long executionId = call.getArgument(0);
                Long targetId = call.getArgument(1);
                if (fixtureTarget.id().value().equals(targetId)
                    && receiptReconciliationRan.compareAndSet(false, true)) {
                  Long operationId = call.getArgument(2);
                  var operation = envOperationLedger.find(operationId).orElseThrow();
                  assertEquals(executionId.longValue(), operation.key().getSourceExecutionId());
                  assertEquals(seed.controlId().longValue(), operation.key().getControlId());
                  new EnvOperationExitQueries(
                          nodeInstanceId, envOperationLedger, daemonServer, Runnable::run)
                      .reconcile(fixtureTarget.id());
                  ReceiptReply reply =
                      awaitReceiptReply(preStartReplies, operationId, EnvOperationReceipt::hasExec);
                  assertEquals(ExecOutcome.State.UNKNOWN, reply.receipt().getExec().getState());
                  assertFalse(reply.query().getSettleOperationIdsList().contains(operationId));
                }
                return call.callRealMethod();
              })
          .when(relayGrants)
          .issueExec(any(), any(), any(), any());

      Path failureMarker = targetWorkdir.resolve("exec-failure.marker");
      CapabilityOutcome execution =
          invokeProcessExec(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              targetWorkdir,
              seed,
              "printf 'ran\\n' >> "
                  + shellQuote(failureMarker.toString())
                  + "; printf 'target-stdout\\n'; printf 'target-stderr\\n' >&2; exit 7");
      assertTrue(receiptReconciliationRan.get(), "the first exec grant must reconcile once");
      assertTrue(execution.error(), "the remote exit status must make process.exec fail");
      execution.assertCapabilityFailure();
      String output = execution.text();
      assertTrue(output.contains("target-stdout"), output);
      assertTrue(output.contains("target-stderr"), output);
      assertTrue(output.contains("[Command exited with code 7.]"), output);
      assertEquals(List.of("ran"), Files.readAllLines(failureMarker));
      assertEquals(fixtureTarget.id().value(), awaitRelayOpen(relayOpens).environmentId());
      assertRemoteExit(seed, fixtureTarget.id(), ExecutionExitState.REMOTE_ACKNOWLEDGED);
      assertEquals(
          7L,
          jdbc.queryForObject(
              "select exit_code from harness_env_operation_exit where execution_id = ?",
              Long.class,
              awaitEnvironmentOperationId(seed, "EXEC", fixtureTarget.id())));

      CapabilityOutcome success =
          invokeProcessExec(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              targetWorkdir,
              seed,
              "printf 'target-success\\n'");
      assertFalse(success.error(), "a zero remote exit status must succeed");
      assertTrue(success.text().contains("target-success"));
      assertEventually(
          () -> acknowledgedRemoteCount(seed, fixtureTarget.id()) == 2L,
          "Studio did not settle both exec receipts");

      Long stopSpace = chatSpaces.create(ADMIN_ID, "env-exec-stop-" + UUID.randomUUID()).id();
      Seed stopSeed =
          seedRunningShell(fixtureSource.id().value(), stopSpace, sourceWorkdir.toString());
      // Only stopSeed is available. A second claim for seed must roll back that lease.
      assertThrows(AssertionError.class, () -> claimInvocation(seed, nodeInstanceId));
      claimToolWork(stopSeed, fixtureSource.id().value());
      // Capture replies only after the production READY control exchange returns from the real
      // target daemon.
      var receiptReplies = new ConcurrentLinkedQueue<ReceiptReply>();
      captureReceiptReplies(fixtureTarget.id(), receiptReplies);

      Path marker = targetWorkdir.resolve("exec-accepted.marker");
      CompletableFuture<CapabilityOutcome> cut =
          invokeProcessExecAsync(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              targetWorkdir,
              stopSeed,
              "printf 'accepted\\n' >> "
                  + shellQuote(marker.toAbsolutePath().toString())
                  + "; sleep 30; exit 23");
      awaitMarker(marker);
      int acceptedRelayOpenCount = relayOpens.size();
      Long startOperationId = awaitEnvironmentOperationId(stopSeed, "EXEC", fixtureTarget.id());
      awaitReceiptReply(
          receiptReplies,
          startOperationId,
          receipt -> receipt.hasExec() && receipt.getExec().getState().name().equals("RUNNING"));
      assertEquals(
          ExecutionExitState.UNCONFIRMED,
          store.readSnapshot(tx -> tx.exits().find(startOperationId).orElseThrow().state()));
      long threadVersion =
          store.readSnapshot(tx -> tx.threads().find(stopSeed.threadId()).orElseThrow().version());
      runtime.stopTurn(
          TurnControlCommands.stop(
              runtime, new StopCommand(stopSeed.threadId(), UUID.randomUUID(), threadVersion)));

      CapabilityOutcome cutResult = cut.get(60, TimeUnit.SECONDS);
      assertTrue(cutResult.error(), "a terminated remote process has no known exit code");
      cutResult.assertCapabilityFailure();
      assertTrue(cutResult.text().contains("command outcome is unknown"), cutResult.text());
      assertEquals(List.of("accepted"), Files.readAllLines(marker));
      assertEquals(
          acceptedRelayOpenCount,
          relayOpens.size(),
          "Stop must not reopen the accepted target relay");
      ReceiptReply execReceipt =
          awaitReceiptReply(
              receiptReplies,
              startOperationId,
              receipt ->
                  receipt.hasExec() && receipt.getExec().getState().name().equals("TERMINATED"));
      assertTrue(
          execReceipt.query().getOperationsList().stream()
              .anyMatch(
                  key ->
                      startOperationId.equals(key.getOperationId())
                          && operationSource(startOperationId).equals(key.getSourceExecutionId())
                          && stopSeed.controlId().equals(key.getControlId())));
      assertEquals(execReceipt.query().getRequestId(), execReceipt.result().getRequestId());
      assertEquals(startOperationId, execReceipt.receipt().getOperation().getOperationId());
      assertFalse(execReceipt.receipt().getExec().hasExitCode());
      assertEventually(
          () ->
              "TERMINATED"
                  .equals(
                      jdbc.queryForObject(
                          "select outcome from harness_env_operation_exit where execution_id = ?",
                          String.class,
                          startOperationId)),
          "Studio did not settle the target TERMINATED receipt");
      var settledExec = store.readSnapshot(tx -> tx.exits().find(startOperationId).orElseThrow());
      assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, settledExec.state());
      assertNull(
          jdbc.queryForObject(
              "select exit_code from harness_env_operation_exit where execution_id = ?",
              Long.class,
              startOperationId));
      assertEquals(
          ThreadExecutionControl.STOPPED,
          store.readSnapshot(
              tx -> tx.threads().find(stopSeed.threadId()).orElseThrow().executionControl()));

      long remoteCountBeforeDenied = remoteFactCount(seed);
      CapabilityOutcome denied =
          invokeProcessExec(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              crossSpaceTarget.id(),
              crossSpaceWorkdir,
              seed,
              "printf 'must-not-run\\n'");
      assertTrue(denied.error(), "Studio must reject a target outside the source channel access");
      denied.assertCapabilityFailure();
      assertTrue(denied.text().contains("not permitted"), denied.text());
      assertFalse(denied.text().contains("must-not-run"));
      assertEquals(remoteCountBeforeDenied, remoteFactCount(seed));
      assertFalse(
          hasAcknowledgedRemote(seed, crossSpaceTarget.id()),
          "an inaccessible target must never report a remote execution exit");

      long remoteCountBeforeInvalidWorkdir = remoteFactCount(seed);
      CapabilityOutcome invalidWorkdir =
          invokeProcessExec(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              Path.of("relative"),
              seed,
              "exit 0");
      invalidWorkdir.assertCapabilityFailure();
      assertTrue(
          invalidWorkdir
              .text()
              .contains("usage: kk-cli environment exec ID --cwd ABS_PATH -- COMMAND"),
          invalidWorkdir.text());
      assertEquals(remoteCountBeforeInvalidWorkdir, remoteFactCount(seed));
      Path sourceFile = sourceWorkdir.resolve("copy-source.txt");
      Path targetFile = targetWorkdir.resolve("copy-target.txt");
      Files.writeString(sourceFile, "copied through kk-cli\n");
      long acknowledgedBeforeCopy = acknowledgedRemoteCount(seed, fixtureTarget.id());
      CapabilityOutcome copied =
          invokeEnvironmentCopy(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureSource.id(),
              fixtureTarget.id(),
              sourceFile,
              targetFile,
              seed);
      assertFalse(copied.error(), copied.text());
      JsonNode receipt = mapper.readTree(copied.text());
      assertEquals(2, receipt.size(), copied.text());
      Long operationId = responseId(receipt, "operationId");
      assertEquals("COMPLETE", receipt.path("status").asText(), copied.text());
      assertCopyAcknowledged(seed, fixtureTarget.id(), operationId);
      assertEquals("copied through kk-cli\n", Files.readString(targetFile));
      assertEventually(
          () -> acknowledgedRemoteCount(seed, fixtureTarget.id()) == acknowledgedBeforeCopy + 1,
          "a completed copy must acknowledge one target-side remote operation");

      // The reverse copy depends on the remote reader but records the local publisher as evidence
      // host.
      Path localDestination = sourceWorkdir.resolve("copied-back.txt");
      var localPublish =
          invokeEnvironmentCopy(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              fixtureSource.id(),
              targetFile,
              localDestination,
              seed);
      assertFalse(localPublish.error(), localPublish.text());
      Long localOperationId = responseId(mapper.readTree(localPublish.text()), "operationId");
      assertCopyAcknowledged(seed, fixtureSource.id(), localOperationId);
      assertEquals(
          fixtureSource.id().value(),
          jdbc.queryForObject(
              "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
              Long.class,
              localOperationId));
      assertEquals("copied through kk-cli\n", Files.readString(localDestination));

      Files.writeString(sourceFile, "replacement must not be copied\n");
      CapabilityOutcome noOverwrite =
          invokeEnvironmentCopy(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureSource.id(),
              fixtureTarget.id(),
              sourceFile,
              targetFile,
              seed);
      noOverwrite.assertCapabilityFailure();
      assertTrue(noOverwrite.text().contains("DESTINATION_EXISTS"), noOverwrite.text());
      assertEquals("copied through kk-cli\n", Files.readString(targetFile));

      Path inaccessibleFile = crossSpaceWorkdir.resolve("must-not-exist.txt");
      long remoteCountBeforeCrossSpaceCopy = remoteFactCount(seed);
      CapabilityOutcome crossSpaceCopy =
          invokeEnvironmentCopy(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureSource.id(),
              crossSpaceTarget.id(),
              sourceFile,
              inaccessibleFile,
              seed);
      crossSpaceCopy.assertCapabilityFailure();
      assertTrue(crossSpaceCopy.text().contains("not permitted"), crossSpaceCopy.text());
      assertFalse(Files.exists(inaccessibleFile));
      assertEquals(
          remoteCountBeforeCrossSpaceCopy,
          remoteFactCount(seed),
          "cross-space copy must be denied before registering a remote execution fact");

      Long inactivePeer = registerProcessPeer(seed, fixtureSource.id());
      long remoteCountBeforeInactive = remoteFactCount(seed);
      long inactiveThreadVersion =
          store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
      runtime.stopTurn(
          TurnControlCommands.stop(
              runtime, new StopCommand(seed.threadId(), UUID.randomUUID(), inactiveThreadVersion)));
      CapabilityOutcome inactive =
          invokeCliProcessExecAsync(
                  fixtureSource.id(),
                  binary,
                  sourceWorkdir,
                  seed,
                  inactivePeer,
                  envExecArgs(
                      fixtureTarget.id(), targetWorkdir, "printf 'inactive-must-not-run\\n'"))
              .get(100, TimeUnit.SECONDS);
      assertTrue(inactive.error(), "a stopped source execution must no longer be authorized");
      inactive.assertCapabilityFailure();
      assertFalse(inactive.text().contains("inactive-must-not-run"));
      assertEquals(
          remoteCountBeforeInactive,
          remoteFactCount(seed),
          "inactive execution must be denied before creating a child execution fact");

      // A completed local publish remains complete, while Stop races a later publish's final
      // authorization after the real preliminary execution lookup has already succeeded.
      Long publishSpace = chatSpaces.create(ADMIN_ID, "env-exec-publish-" + UUID.randomUUID()).id();
      Seed publishSeed =
          seedRunningShell(fixtureSource.id().value(), publishSpace, sourceWorkdir.toString());
      claimToolWork(publishSeed, fixtureSource.id().value());
      Path publishedCopy = sourceWorkdir.resolve("published-before-stop.txt");
      CapabilityOutcome published =
          invokeEnvironmentCopy(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              fixtureSource.id(),
              targetFile,
              publishedCopy,
              publishSeed);
      assertFalse(published.error(), published.text());
      Long publishedOperationId = responseId(mapper.readTree(published.text()), "operationId");
      assertCopyAcknowledged(publishSeed, fixtureSource.id(), publishedOperationId);
      assertEquals(
          "COMPLETE",
          jdbc.queryForObject(
              "select outcome from harness_env_operation_exit where execution_id = ?",
              String.class,
              publishedOperationId));

      var publishLocalCall = new ThreadLocal<Boolean>();
      var preliminaryAuthorization = new AtomicReference<Optional<ExecutionLookup.Execution>>();
      var preliminaryLookupEntered = new CountDownLatch(1);
      var resumePreliminaryLookup = new CountDownLatch(1);
      // The next CLI call has not been sent; background receipt probes do not dispatch here.
      doAnswer(
              call -> {
                ExecutionCall executionCall = call.getArgument(2);
                boolean publishLocal =
                    "env.cp".equals(executionCall.getOperation())
                        && executionCall.getArgsCount() == 2
                        && "publish-local".equals(executionCall.getArgs(0))
                        && publishSeed
                            .controlId()
                            .equals(executionCall.getExecution().getControlId());
                if (!publishLocal) {
                  return call.callRealMethod();
                }
                publishLocalCall.set(true);
                try {
                  return call.callRealMethod();
                } finally {
                  publishLocalCall.remove();
                }
              })
          .when(executionOperations)
          .handle(any(EnvironmentId.class), any(), any(ExecutionCall.class));
      hooks.afterLookup.set(
          authorization -> {
            if (!Boolean.TRUE.equals(publishLocalCall.get())) {
              return;
            }
            preliminaryAuthorization.set(authorization);
            preliminaryLookupEntered.countDown();
            assertTrue(
                resumePreliminaryLookup.await(30, TimeUnit.SECONDS),
                "timed out waiting to resume preliminary publish-local authorization");
          });

      Path racedCopy = sourceWorkdir.resolve("publish-raced-with-stop.txt");
      CompletableFuture<CapabilityOutcome> racedPublish =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return invokeEnvironmentCopy(
                      fixtureSource.id(),
                      binary,
                      sourceWorkdir,
                      fixtureTarget.id(),
                      fixtureSource.id(),
                      targetFile,
                      racedCopy,
                      publishSeed);
                } catch (Exception failure) {
                  throw new RuntimeException(failure);
                }
              });
      assertTrue(
          preliminaryLookupEntered.await(30, TimeUnit.SECONDS),
          "publish-local did not complete its preliminary execution authorization");
      try {
        assertNotNull(preliminaryAuthorization.get(), "preliminary lookup was not observed");
        assertTrue(
            preliminaryAuthorization.get().isPresent(),
            "the active execution must pass the preliminary authorization");
        long publishThreadVersion =
            store.readSnapshot(
                tx -> tx.threads().find(publishSeed.threadId()).orElseThrow().version());
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(publishSeed.threadId(), UUID.randomUUID(), publishThreadVersion)));
        assertEquals(
            ThreadExecutionControl.STOPPED,
            store.readSnapshot(
                tx -> tx.threads().find(publishSeed.threadId()).orElseThrow().executionControl()));
      } finally {
        resumePreliminaryLookup.countDown();
      }
      CapabilityOutcome racedPublishResult = racedPublish.get(100, TimeUnit.SECONDS);
      assertEquals(
          "COMPLETE",
          jdbc.queryForObject(
              "select outcome from harness_env_operation_exit where execution_id = ?",
              String.class,
              publishedOperationId),
          "Stop must not revoke or rewrite an earlier published COMPLETE copy");
      assertTrue(
          racedPublishResult.error(),
          "publish-local must be denied when Stop wins after preliminary authorization");
      racedPublishResult.assertCapabilityFailure();
      assertTrue(racedPublishResult.text().contains("FAILED"), racedPublishResult.text());
      assertFalse(Files.exists(racedCopy));
      assertEquals(List.of(), CopyStagingFiles.of(racedCopy));
      assertEquals(Files.readString(targetFile), Files.readString(publishedCopy));

      // Hold off probing until the revoked source Daemon is gone. Only the READY target
      // can supply the exit proof; the source must not settle its own operation.
      receiptReplies.clear();
      UUID targetGeneration = daemonServer.routeGeneration(fixtureTarget.id()).orElseThrow();
      UUID targetInstance =
          jdbc.queryForObject(
              "select daemon_instance_id from environment_connection where environment_id = ?",
              UUID.class,
              fixtureTarget.id().value());
      captureReceiptReplies(
          fixtureTarget.id(),
          receiptReplies,
          () ->
              !source.process().isAlive()
                  && daemonServer
                      .routeGeneration(fixtureTarget.id())
                      .filter(generation -> !targetGeneration.equals(generation))
                      .isPresent());
      Long revokedSpace = chatSpaces.create(ADMIN_ID, "env-exec-revoked-" + UUID.randomUUID()).id();
      Seed revokedSeed =
          seedRunningShell(fixtureSource.id().value(), revokedSpace, sourceWorkdir.toString());
      claimToolWork(revokedSeed, fixtureSource.id().value());
      Path revokedMarker = targetWorkdir.resolve("exec-revoked.marker");
      invokeProcessExecAsync(
          fixtureSource.id(),
          binary,
          sourceWorkdir,
          fixtureTarget.id(),
          targetWorkdir,
          revokedSeed,
          "printf 'accepted\\n' >> " + shellQuote(revokedMarker.toString()) + "; sleep 30");
      awaitMarker(revokedMarker);
      int relayOpenCountBeforeRevoked = relayOpens.size();
      Long revokedOperation = awaitEnvironmentOperationId(revokedSeed, "EXEC", fixtureTarget.id());
      runtime.stopRevokedTurns(
          List.of(revokedSeed.threadId()),
          turn -> false,
          (turn, fact) -> fixtureTarget.id().equals(fact.environmentId()));
      var waiting = store.readSnapshot(tx -> tx.exits().find(revokedOperation).orElseThrow());
      assertNotNull(waiting.accessRevokedAt());
      assertEquals(ExecutionExitState.UNCONFIRMED, waiting.state());
      source.close();
      assertFalse(source.process().isAlive());
      targetDisconnect.get().run();
      assertEventually(
          () ->
              daemonServer.connectionIdentity(fixtureTarget.id()).isPresent()
                  && daemonServer
                      .routeGeneration(fixtureTarget.id())
                      .filter(generation -> !targetGeneration.equals(generation))
                      .isPresent(),
          "target did not reconnect on a new READY route");
      assertEquals(
          targetInstance,
          jdbc.queryForObject(
              "select daemon_instance_id from environment_connection where environment_id = ?",
              UUID.class,
              fixtureTarget.id().value()));
      awaitReceiptReply(
          receiptReplies,
          revokedOperation,
          value -> value.hasExec() && value.getExec().getState().name().equals("TERMINATED"));
      assertEventually(
          () ->
              store.readSnapshot(tx -> tx.exits().find(revokedOperation).orElseThrow().state())
                  == ExecutionExitState.REMOTE_ACKNOWLEDGED,
          "Studio did not settle after the source exited");
      assertEquals(relayOpenCountBeforeRevoked, relayOpens.size());
      assertEquals(List.of("accepted"), Files.readAllLines(revokedMarker));
    }
  }

  @Test
  void realCliManagedWorkspaceReadsSavedCheckpointsAndDiff(@TempDir Path temp) throws Exception {
    managedWorkspaceScenario().checkpointsAndDiff(temp);
  }

  @Test
  void realCliManagedWorkspaceRequiresScopedRebuildConfirmation(@TempDir Path temp)
      throws Exception {
    managedWorkspaceScenario().rebuild(temp);
  }

  @Test
  void realCliManagedSessionForkCopiesOnlyHistoryThroughTheCut(@TempDir Path temp)
      throws Exception {
    managedWorkspaceScenario().fork(temp);
  }

  @Test
  void managedComparisonPinsLiveFilesWithoutChangingEitherBranch(
      @TempDir Path temp,
      @Autowired HostWorkspace workspace,
      @Autowired WorkspaceMergeMaterials materials)
      throws Exception {
    managedWorkspaceScenario().compare(temp, hosts, workspace, materials);
  }

  private RealManagedWorkspaceScenario managedWorkspaceScenario() {
    return new RealManagedWorkspaceScenario(
        this, accounts, chatSpaces, jdbc, store, defaultAgentId());
  }

  @Test
  void realCliResourceDownloadPublishesScopedTempAndRejectsInvalidGrants(
      @TempDir Path temp, @Autowired RealResourceDownloadScenario scenario) throws Exception {
    scenario.run(temp, this, this::createWorkflowAgent);
  }

  void revokeFixtureSpace(Long actor, Long space) {
    Long owner = accounts.create("other-space-owner", PASSWORD, StudioRole.USER).id();
    chatSpaces.putMember(actor, space, owner);
    chatSpaces.transfer(actor, space, owner, chatSpaces.requireMember(actor, space).version());
    chatSpaces.removeMember(owner, space, actor);
  }

  @Test
  void realCliSessionExportPublishesOnlyVisibleHistoryAndRejectsCrossSpace(@TempDir Path temp)
      throws Exception {
    StudioAccountService.Login admin = accounts.login("kkstudio", PASSWORD);
    Long space = chatSpaces.create(ADMIN_ID, "session-export-" + UUID.randomUUID()).id();
    String privateMarker = "PRIVATE-SESSION-EXPORT-CWD-" + UUID.randomUUID();
    try (var cli =
        openRealCli(
            temp, admin, space, defaultAgentId(), "session-export", privateMarker, privateMarker)) {
      Path workdir = cli.workdir();
      Long otherSpace =
          chatSpaces.create(ADMIN_ID, "session-export-other-" + UUID.randomUUID()).id();
      Seed otherSpaceSeed =
          seedRunningShell(cli.environment().value(), otherSpace, workdir.toString());
      revokeFixtureSpace(ADMIN_ID, otherSpace);
      JsonNode receipt = cli.ok("thread", "history", "export", cli.threadId().toString());
      String returnedPath = receipt.path("path").asText();
      assertFalse(returnedPath.isBlank(), receipt.toString());
      Path exportPath = Path.of(returnedPath).toAbsolutePath().normalize();
      Path managedTemp =
          workdir
              .resolve(".kk-studio/temp")
              .resolve(studioIdentity.deploymentId().toString())
              .resolve(cli.environment().toString());
      assertEquals(managedTemp, exportPath.getParent().getParent(), returnedPath);
      UUID managedEntryId = UUID.fromString(exportPath.getParent().getFileName().toString());
      assertEquals(managedEntryId.toString(), exportPath.getParent().getFileName().toString());
      assertEquals("thread-" + cli.threadId() + "-history.md", exportPath.getFileName().toString());
      assertTrue(Files.isRegularFile(exportPath), returnedPath);
      byte[] exportedBytes = Files.readAllBytes(exportPath);
      String exportedText = new String(exportedBytes, StandardCharsets.UTF_8);
      assertTrue(exportedText.contains("hello"), exportedText);
      assertTrue(exportedText.contains("Tool: shell"), exportedText);
      assertTrue(exportedText.contains("assistant reply"), exportedText);
      assertFalse(exportedText.contains(privateMarker), exportedText);

      long publishedReceipts = countDirectories(managedTemp);
      CapabilityOutcome denied =
          cli.run("thread", "history", "export", otherSpaceSeed.threadId().toString());
      assertTrue(denied.error(), "a session in another Chat Space must be rejected");
      denied.assertCapabilityFailure();
      assertEquals(publishedReceipts, countDirectories(managedTemp));
    }
  }

  @Test
  void realCliBusinessWorkflowUsesExecutionActorAndPersistsWebVisibleState(@TempDir Path temp)
      throws Exception {
    String username = "cli-workflow-owner";
    accounts.create(username, PASSWORD, StudioRole.USER);
    var owner = accounts.login(username, PASSWORD);
    Long actor = owner.user().id();
    Long space = chatSpaces.create(actor, "CLI workflow").id();
    Long otherSpace = chatSpaces.create(actor, "Other CLI space").id();
    Long foreignGroup =
        directory
            .createGroup(
                actor, otherSpace, new ChatSpaceDirectory.CreateGroup(null, "Other folder"))
            .id();
    Long folder =
        directory
            .createGroup(actor, space, new ChatSpaceDirectory.CreateGroup(null, "Intake folder"))
            .id();
    Long agent = createWorkflowAgent(actor);
    try (var cli =
        openRealCli(temp, owner, space, agent, "workflow-host", "workflow space", null)) {
      new CliBusinessWorkflow(cli, owner, space).verify(agent, folder, otherSpace, foreignGroup);
    }
  }

  @Test
  void realCliIsolatesCreationKeysByActorAndRejectsStaleSharedRenames(
      @TempDir Path ownerHome, @TempDir Path memberHome) throws Exception {
    accounts.create("cli-shared-owner", PASSWORD, StudioRole.USER);
    accounts.create("cli-shared-member", PASSWORD, StudioRole.USER);
    var owner = accounts.login("cli-shared-owner", PASSWORD);
    var member = accounts.login("cli-shared-member", PASSWORD);
    Long space = chatSpaces.create(owner.user().id(), "Shared CLI space").id();
    chatSpaces.putMember(owner.user().id(), space, member.user().id());
    Long ownerAgent = createWorkflowAgent(owner.user().id());
    Long memberAgent = createWorkflowAgent(member.user().id());
    try (var first = openRealCli(ownerHome, owner, space, ownerAgent, "owner-host", "work", null);
        var second =
            openRealCli(memberHome, member, space, memberAgent, "member-host", "work", null)) {
      new CliBusinessWorkflow(first, owner, space)
          .verifySharedWrites(
              ownerAgent, new CliBusinessWorkflow(second, member, space), memberAgent);
    }
  }

  @Test
  void realCliMemberCannotSelfConfirmBranchDeletion(@TempDir Path temp) throws Exception {
    String username = "cli-workflow-member";
    accounts.create(username, PASSWORD, StudioRole.USER);
    var member = accounts.login(username, PASSWORD);
    assertEquals(StudioRole.USER, member.user().role());
    Long actor = member.user().id();
    Long space = chatSpaces.create(ADMIN_ID, "Member CLI space").id();
    chatSpaces.putMember(ADMIN_ID, space, actor);
    Long agent = createWorkflowAgent(actor);
    try (var cli = openRealCli(temp, member, space, agent, "member-host", "workspace", null)) {
      new CliBusinessWorkflow(cli, member, space).verifyMemberDeletePreview(agent);
    }
  }

  private Long createWorkflowAgent(Long actor) {
    Long agent = nextId();
    assertEquals(
        1,
        jdbc.update(
            """
            with owned_provider as (
              insert into provider (id, owner_user_id, name, kind, base_url, credential)
              values (?, ?, 'workflow-stub', 'openai', 'http://127.0.0.1:1/v1', 'fixture-only')
              returning id, owner_user_id
            ), owned_model as (
              insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)
              select ?, p.owner_user_id, 'workflow-model', 'MODEL', p.id, 'stub', m.config
              from owned_provider p cross join model m join agent a on m.id = a.default_model_id
              where a.id = ?
              returning id, owner_user_id
            )
            insert into agent (id, owner_user_id, name, driver, default_model_id, variant, cli_permissions)
            select ?, owner_user_id, 'workflow-agent', 'builtin', id, 'default', '{READ,COLLABORATE,ORGANIZE,MANAGE_SCHEDULE,DELETE}' from owned_model
            """,
            nextId(),
            actor,
            nextId(),
            defaultAgentId(),
            agent));
    return agent;
  }

  RealExecutionCli openRealCli(
      Path temp,
      StudioAccountService.Login user,
      Long space,
      Long agent,
      String environmentName,
      String workspaceName,
      String privateMarker)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    Environment environment = createEnvironment(http, studio, user.token(), environmentName);
    Path binary =
        DaemonBinary.build(
            DaemonBinary.repositoryRoot(), temp.resolve("kk-cli" + (isWindows() ? ".exe" : "")));
    Path workdir = Files.createDirectory(temp.resolve(workspaceName));
    Path cardRoot = temp.resolve("cards");
    bind(http, studio, user.token(), environment, binary, cardRoot, workdir);
    DaemonProcess daemon = startDaemon(binary, environment, cardRoot, workdir);
    try {
      awaitReady(environment.id());
      Seed seed =
          seedRunningShell(
              environment.id().value(),
              space,
              workdir.toString(),
              privateMarker,
              user.user().id(),
              agent);
      claimToolWork(seed, environment.id().value());
      return new RealExecutionCli(
          mapper,
          studio,
          environment.id(),
          workdir,
          seed.sessionId(),
          seed.threadId(),
          seed.controlId(),
          new LiveCommand(environment.id(), binary, workdir, seed),
          daemon);
    } catch (Exception | AssertionError failure) {
      try {
        daemon.close();
      } catch (Exception | AssertionError cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  interface WebApproval {
    String confirm(JsonNode preview) throws Exception;
  }

  final class LiveCommand implements RealExecutionCli.Command {
    private final EnvironmentId environment;
    private final Path binary;
    private final Path workdir;
    private final Seed seed;

    LiveCommand(EnvironmentId environment, Path binary, Path workdir, Seed seed) {
      this.environment = environment;
      this.binary = binary;
      this.workdir = workdir;
      this.seed = seed;
    }

    private String arguments(boolean jsonOutput, String[] args) {
      return (jsonOutput ? "--json " : "")
          + Arrays.stream(args)
              .map(EnvironmentExecProcessIntegrationTest::shellQuote)
              .collect(Collectors.joining(" "));
    }

    @Override
    public CapabilityOutcome run(boolean jsonOutput, String... args) throws Exception {
      return invokeCliProcessExec(environment, binary, workdir, seed, arguments(jsonOutput, args));
    }

    // The Web user's approval is bound to one live shell execution. Never store the token on disk.
    JsonNode approved(WebApproval user, String... args) throws Exception {
      String file = UUID.randomUUID().toString();
      String command = arguments(true, args);
      String script =
          command
              + " > "
              + file
              + ".tmp && mkfifo -m 600 "
              + file
              + ".pipe && mv "
              + file
              + ".tmp "
              + file
              + " && read approval < "
              + file
              + ".pipe && test -n \"$approval\" && "
              + shellQuote(binary.toAbsolutePath().toString())
              + " "
              + command
              + " --confirmation \"$approval\"";
      var done =
          invokeCliProcessExecAsync(
              environment, binary, workdir, seed, registerProcessPeer(seed, environment), script);
      Path preview = workdir.resolve(file);
      awaitMarker(preview);
      try (var pipe =
          FileChannel.open(
              workdir.resolve(file + ".pipe"), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
        String token = "";
        try {
          token = user.confirm(mapper.readTree(Files.readString(preview)));
        } finally {
          pipe.write(StandardCharsets.UTF_8.encode(token + "\n"));
        }
        var result = done.get(30, TimeUnit.SECONDS);
        assertFalse(result.error(), "approved CLI command failed");
        return mapper.readTree(result.text());
      }
    }
  }

  @Test
  void realCliThreadControlsRespectExecutionIdentity(@TempDir Path temp) throws Exception {
    new RealThreadControlScenario(
            store, runtime, jdbc, accounts, chatSpaces, shellJobProcessor, nodeInstanceId)
        .verify(temp, this::openRealCli);
  }

  // Default probe: a shell's authorized kk-cli reaches an explicitly approved offline peer.
  @Test
  void shellQueriesTheTrustedLocalLanguageServer(@TempDir Path temp) throws Exception {
    Path workdir = Files.createDirectory(temp.resolve("workspace"));
    Path source =
        Files.writeString(workdir.resolve("Sample.java"), "class Sample {\n  int a;\n}\n");
    Files.writeString(workdir.resolve("pom.xml"), "<project/>\n");
    Path queries = temp.resolve("queries");
    Path launcher = offlineLspLauncher(temp, queries);
    exerciseShellLsp(
        temp,
        workdir,
        buildLspFixtureDaemon(temp, launcher),
        null,
        cli -> {
          LspInteropFixture.assertServerStatus(cli, "jdtls", "SYSTEM");
          assertEquals(
              source.toRealPath() + ":2:7",
              cli.run("lsp", "goto-definition", "Sample.java", "--line", "2", "--character", "7")
                  .strip());
          assertEquals(List.of("1:6"), Files.readAllLines(queries));
        });
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "KK_LOCALAGENT_PRODUCTION_TEST", matches = "1")
  void shellQueriesTheManagedLanguageServer(@TempDir Path temp) throws Exception {
    Path workdir = Files.createDirectory(temp.resolve("workspace"));
    Path definition = LspInteropFixture.typeScriptWorkspace(workdir);
    String nodePath = System.getenv("KK_LOCALAGENT_TEST_NODE");
    assertNotNull(nodePath, "KK_LOCALAGENT_TEST_NODE is required for the managed runtime");
    Path node = LspInteropFixture.bundleNode(temp, Path.of(nodePath));
    Path binary = DaemonBinary.build(DaemonBinary.repositoryRoot(), temp.resolve("kk-cli"));
    exerciseShellLsp(
        temp,
        workdir,
        binary,
        node,
        cli -> LspInteropFixture.assertManagedTypeScript(definition, cli));
  }

  @FunctionalInterface
  private interface LspProbe {
    void run(LspInteropFixture.AuthorizedCli cli) throws Exception;
  }

  private void exerciseShellLsp(Path temp, Path workdir, Path binary, Path node, LspProbe probe)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    try (HttpClient http = HttpClient.newHttpClient()) {
      var admin = accounts.login("kkstudio", PASSWORD);
      Environment environment = createEnvironment(http, studio, admin.token(), "shell-lsp");
      Path cardRoot = temp.resolve("cards");
      bind(http, studio, admin.token(), environment, binary, cardRoot, workdir);
      if (node != null) {
        LspInteropFixture.stageTypeScriptPackage(
            DaemonBinary.repositoryRoot(), temp, cardRoot.resolve(selector(environment)), node);
      }
      try (DaemonProcess daemon = startDaemon(binary, environment, cardRoot, workdir)) {
        awaitCapabilities(environment.id(), EnvironmentCapabilityIds.PROCESS_EXEC.value());
        Long space = chatSpaces.create(ADMIN_ID, "shell-lsp-" + UUID.randomUUID()).id();
        Seed seed = seedRunningShell(environment.id().value(), space, workdir.toString());
        claimToolWork(seed, environment.id().value());
        probe.run(
            args -> {
              String command =
                  Arrays.stream(args)
                      .map(EnvironmentExecProcessIntegrationTest::shellQuote)
                      .collect(Collectors.joining(" "));
              var outcome = invokeCliProcessExec(environment.id(), binary, workdir, seed, command);
              assertFalse(outcome.error(), outcome.text());
              return outcome.text();
            });
      }
    }
  }

  private Path buildLspFixtureDaemon(Path temp, Path launcher) throws IOException {
    // Supply the fixture through the native catalog's local system approval, not Studio config.
    Path repo = DaemonBinary.repositoryRoot();
    Path source = repo.resolve("environment/cmd/kk-cli/production.go");
    String production = Files.readString(source);
    String catalog = "lsp.NewLocalService(lsp.LocalOptions{";
    assertEquals(1, production.split(Pattern.quote(catalog), -1).length - 1);
    Path replacement =
        Files.writeString(
            temp.resolve("production.go"),
            production.replace(
                catalog,
                catalog
                    + "\nSystem: map[string]lsp.SystemVersion{\"jdtls\":{Path:"
                    + mapper.writeValueAsString(launcher.toRealPath().toString())
                    + ", Version:\"test\", SHA256:\""
                    + Sha256.hex(Files.readAllBytes(launcher))
                    + "\"}},"));
    Path overlay =
        Files.writeString(
            temp.resolve("lsp-overlay.json"),
            mapper.writeValueAsString(
                Map.of("Replace", Map.of(source.toString(), replacement.toString()))));
    return DaemonBinary.build(repo, temp.resolve("kk-cli"), overlay);
  }

  private static Path offlineLspLauncher(Path temp, Path queries) throws IOException {
    Path java = Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
    String classpath =
        Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .map(entry -> Path.of(entry).toAbsolutePath().toString())
            .collect(Collectors.joining(File.pathSeparator));
    Path launcher =
        Files.writeString(
            temp.resolve("jdtls"),
            "#!/bin/sh\nexec "
                + shellQuote(java.toString())
                + " -cp "
                + shellQuote(classpath)
                + " "
                + LspInteropFixture.class.getName()
                + " "
                + shellQuote(queries.toString())
                + "\n");
    assertTrue(launcher.toFile().setExecutable(true, true));
    return launcher;
  }

  @Test
  void realCliCopyRejectsWrongDigestAndRecoversLostPublicationReceipt(@TempDir Path temp)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    var admin = accounts.login("kkstudio", PASSWORD);
    var source = createEnvironment(http, studio, admin.token(), "env-copy-fault-source");
    var target = createEnvironment(http, studio, admin.token(), "env-copy-fault-target");
    Path repo = DaemonBinary.repositoryRoot();
    String executable = "kk-cli" + (isWindows() ? ".exe" : "");
    Path binary = DaemonBinary.build(repo, temp.resolve(executable));
    Path targetBinary = buildCopyFaultTarget(repo, temp, executable);
    Path sourceWorkdir = Files.createDirectory(temp.resolve("source-workspace"));
    Path targetWorkdir = Files.createDirectory(temp.resolve("target-workspace"));
    Path cardRoot = temp.resolve("cards");
    bind(http, studio, admin.token(), source, binary, cardRoot, sourceWorkdir);
    bind(http, studio, admin.token(), target, targetBinary, cardRoot, targetWorkdir);

    var receiptReplies = new ConcurrentLinkedQueue<ReceiptReply>();
    captureReceiptReplies(target.id(), receiptReplies);

    try (DaemonProcess sourceProcess = startDaemon(binary, source, cardRoot, sourceWorkdir);
        DaemonProcess targetProcess = startDaemon(targetBinary, target, cardRoot, targetWorkdir)) {
      awaitReady(source.id());
      awaitReady(target.id());
      assertEquals(
          1,
          jdbc.update(
              "update agent set cli_permissions='{READ,COLLABORATE}' where id=?",
              defaultAgentId()));
      Long space = chatSpaces.create(ADMIN_ID, "env-copy-fault-" + UUID.randomUUID()).id();
      Seed seed = seedRunningShell(source.id().value(), space, sourceWorkdir.toString());
      claimToolWork(seed, source.id().value());
      String contents = "the original source bytes\n";
      Path sourceFile = Files.writeString(sourceWorkdir.resolve("source.bin"), contents);

      // A same-size corruption must reach the target's digest check, not its size check.
      Set<Long> priorOperations = environmentOperationIds(seed, "COPY");
      Path rejected = targetWorkdir.resolve("digest-mismatch.bin");
      var mismatch =
          invokeEnvironmentCopy(
              source.id(),
              binary,
              sourceWorkdir,
              source.id(),
              target.id(),
              sourceFile,
              rejected,
              seed);
      mismatch.assertCapabilityFailure();
      assertTrue(mismatch.text().contains("DIGEST_MISMATCH"), mismatch.text());
      assertFalse(Files.exists(rejected));
      assertEquals(List.of(), CopyStagingFiles.of(targetWorkdir.resolve("digest-mismatch.bin")));
      assertEquals(contents, Files.readString(sourceFile));
      Long rejectedOperation =
          awaitNewEnvironmentOperationId(seed, "COPY", target.id(), priorOperations);
      assertCopyAcknowledged(seed, target.id(), rejectedOperation);

      // The target suppresses only the original terminal response, after publication.
      Set<Long> rejectedAndPriorOperations = environmentOperationIds(seed, "COPY");
      Path published = targetWorkdir.resolve("lost-receipt.bin");
      var recovery =
          invokeEnvironmentCopy(
              source.id(),
              binary,
              sourceWorkdir,
              source.id(),
              target.id(),
              sourceFile,
              published,
              seed);
      assertFalse(recovery.error(), recovery.text());
      JsonNode receipt = mapper.readTree(recovery.text());
      Long operationId = responseId(receipt, "operationId");
      assertEquals("COMPLETE", receipt.path("status").asText());
      assertEquals(
          operationId,
          awaitNewEnvironmentOperationId(seed, "COPY", target.id(), rejectedAndPriorOperations));
      awaitReceiptReply(
          receiptReplies,
          operationId,
          outcome -> outcome.hasCopy() && outcome.getCopy().name().equals("PENDING"));
      ReceiptReply copyReceipt =
          awaitReceiptReply(
              receiptReplies,
              operationId,
              outcome -> outcome.hasCopy() && outcome.getCopy().name().equals("COMPLETE"));
      assertTrue(
          copyReceipt.query().getOperationsList().stream()
              .anyMatch(
                  key ->
                      operationId.equals(key.getOperationId())
                          && operationSource(operationId).equals(key.getSourceExecutionId())
                          && seed.controlId().equals(key.getControlId())));
      assertEquals(copyReceipt.query().getRequestId(), copyReceipt.result().getRequestId());
      assertEquals(operationId, copyReceipt.receipt().getOperation().getOperationId());
      assertEquals(EnvOperationKey.Kind.COPY, copyReceipt.receipt().getOperation().getKind());
      assertEventually(
          () ->
              jdbc.queryForObject(
                      "select outcome from harness_env_operation_exit where execution_id = ?",
                      String.class,
                      operationId)
                  .equals("COMPLETE"),
          "Studio did not settle the target COMPLETE copy receipt");
      assertEquals(
          List.of(operationId.toString()),
          Files.readAllLines(targetWorkdir.resolve("lost-receipt.bin.publications")));
      assertEquals(contents, Files.readString(published));
      assertEquals(contents, Files.readString(sourceFile));
      assertEquals(List.of(), CopyStagingFiles.of(targetWorkdir.resolve("lost-receipt.bin")));
      assertEquals(
          target.id().value(),
          jdbc.queryForObject(
              "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
              Long.class,
              operationId));
      assertCopyAcknowledged(seed, target.id(), operationId);
    }
  }

  private void assertCopyAcknowledged(Seed seed, EnvironmentId target, Long operationId)
      throws Exception {
    assertEventually(
        () ->
            store.readSnapshot(tx -> tx.exits().find(operationId).orElseThrow().state())
                == ExecutionExitState.REMOTE_ACKNOWLEDGED,
        "Studio did not settle copy " + operationId);
    var fact = store.readSnapshot(tx -> tx.exits().find(operationId).orElseThrow());
    assertEquals(seed.parentExecutionId(), fact.parentExecutionId());
    assertEquals(target, fact.environmentId());
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, fact.state());
  }

  private Path buildCopyFaultTarget(Path repo, Path temp, String executable) throws IOException {
    // Build a target-only Go overlay so no runtime fault switch ships with the Daemon.
    Path transport = repo.resolve("environment/internal/transport");
    Path sourceFile = transport.resolve("copy_file.go");
    String source = Files.readString(sourceFile);
    String copyInput = "&copyContextReader{ctx: ctx, reader: stream}";
    String publish =
        "status = temp.PublishCopy(grant.GetWritePath(), "
            + copyInput
            + ", *open.Size, open.GetSha256(),";
    String finished =
        "outcomes.FinishCopy(grant.GetExecutionId(), grant.GetControlId(), reference, status)\n"
            + "\t\tfinished = true";
    assertEquals(
        1, source.split(Pattern.quote(publish), -1).length - 1, "staging hook anchor changed");
    assertEquals(
        1, source.split(Pattern.quote(finished), -1).length - 1, "receipt hook anchor changed");
    Path replacement =
        Files.writeString(
            temp.resolve("copy_file.go"),
            source
                .replace(
                    publish,
                    "status = temp.PublishCopy(grant.GetWritePath(), copyFaultInput(grant.GetWritePath(), "
                        + copyInput
                        + "), *open.Size, open.GetSha256(),")
                .replace(
                    finished,
                    finished
                        + "\n\t\tif copyFaultBeforeResult(grant.GetWritePath(), strconv.FormatInt(reference, 10), stream, status) { return }"));
    Path controlFile = transport.resolve("env_operation_receipt.go");
    String controlSource = Files.readString(controlFile);
    String controlOutcome = "EnvOperationReceipt_Copy{Copy: outcome}";
    assertEquals(
        1,
        controlSource.split(Pattern.quote(controlOutcome), -1).length - 1,
        "control receipt hook anchor changed");
    Path controlReplacement =
        Files.writeString(
            temp.resolve("env_operation_receipt.go"),
            controlSource
                .replace("\"log/slog\"", "\"log/slog\"\n\t\"strconv\"")
                .replace(
                    controlOutcome,
                    "EnvOperationReceipt_Copy{Copy: copyFaultControlOutcome(strconv.FormatInt(reference, 10), outcome)}"));
    Path injector = temp.resolve("copy_fault.go");
    try (var resource = getClass().getResourceAsStream("environment/copy_fault.go.txt")) {
      assertNotNull(resource);
      Files.copy(resource, injector);
    }
    Path overlay = temp.resolve("copy-fault-overlay.json");
    Files.writeString(
        overlay,
        mapper.writeValueAsString(
            Map.of(
                "Replace",
                Map.of(
                    sourceFile.toString(), replacement.toString(),
                    controlFile.toString(), controlReplacement.toString(),
                    transport.resolve("copy_fault.go").toString(), injector.toString()))));
    return DaemonBinary.build(repo, temp.resolve("fault-target").resolve(executable), overlay);
  }

  private static Long responseId(JsonNode response, String field) {
    JsonNode value = response.path(field);
    assertTrue(value.isString(), response.toString());
    return DecimalLongs.parsePositive(value.asText(), field);
  }

  private Environment createEnvironment(HttpClient http, URI studio, String token, String name)
      throws Exception {

    HttpRequest request =
        HttpRequest.newBuilder(studio.resolve("/api/platform/environments"))
            .timeout(Duration.ofSeconds(15))
            .header("Origin", studio.toString())
            .header("Cookie", StudioBrowserSession.COOKIE + "=" + token)
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(Map.of("name", name, "daemonConfig", Map.of()))))
            .build();
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(201, response.statusCode(), response.body());
    var json = mapper.readTree(response.body());
    return new Environment(EnvironmentId.of(responseId(json, "id")), json.path("version").asText());
  }

  private void bind(
      HttpClient http,
      URI studio,
      String token,
      Environment environment,
      Path binary,
      Path cardRoot,
      Path workdir)
      throws Exception {
    var request =
        HttpRequest.newBuilder(
                studio.resolve("/api/platform/environments/" + environment.id() + "/bind-codes"))
            .timeout(Duration.ofSeconds(15))
            .header("Origin", studio.toString())
            .header("Cookie", StudioBrowserSession.COOKIE + "=" + token)
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(Map.of("expectedVersion", environment.version()))))
            .build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), "Studio did not issue a binding code");
    String code = mapper.readTree(response.body()).path("code").asText();
    assertFalse(code.isBlank(), "Studio returned an empty binding code");
    var builder =
        daemonCommand(
            workdir,
            "bind.log",
            binary.toString(),
            "daemon",
            "bind",
            "--studio",
            studio.toString(),
            "--env",
            selector(environment),
            "--card-root",
            cardRoot.toString());
    try (var binding = new DaemonProcess(builder.start())) {
      try (var input = binding.process().getOutputStream()) {
        input.write((code + "\n").getBytes(StandardCharsets.UTF_8));
      }
      assertTrue(binding.process().waitFor(15, TimeUnit.SECONDS), "kk-cli daemon bind timed out");
      assertEquals(0, binding.process().exitValue(), "kk-cli daemon bind failed");
    }
  }

  private String selector(Environment environment) {
    return studioIdentity.deploymentId() + "." + environment.id();
  }

  private DaemonProcess startDaemon(
      Path binary, Environment environment, Path cardRoot, Path workdir) throws IOException {
    return new DaemonProcess(
        daemonCommand(
                workdir,
                "daemon.log",
                binary.toString(),
                "daemon",
                "start",
                selector(environment),
                "--card-root",
                cardRoot.toString())
            .start());
  }

  private static ProcessBuilder daemonCommand(Path workdir, String log, String... command) {
    ProcessBuilder builder = new ProcessBuilder(command).directory(workdir.toFile());
    builder.environment().put("HOME", workdir.toString());
    builder.environment().put("USERPROFILE", workdir.toString());
    builder.environment().remove("GODEBUG");
    return builder.redirectErrorStream(true).redirectOutput(workdir.resolve(log).toFile());
  }

  private void awaitReady(EnvironmentId environment) throws Exception {
    awaitCapabilities(environment, EnvironmentCapabilityIds.PROCESS_EXEC.value(), "exec", "file");
  }

  private void awaitCapabilities(EnvironmentId environment, String... capabilities)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    boolean negotiated = false;
    while (System.nanoTime() < deadline && !negotiated) {
      negotiated =
          Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      "select exists (select 1 from environment_connection "
                          + "where environment_id = ? and enabled_capabilities @> cast(? as jsonb))",
                      Boolean.class,
                      environment.value(),
                      mapper.writeValueAsString(capabilities)))
              && daemonServer.connectionIdentity(environment).isPresent();
      if (!negotiated) {
        Thread.sleep(50);
      }
    }
    assertTrue(
        negotiated,
        "real daemon did not become READY with "
            + Arrays.toString(capabilities)
            + " enabled: "
            + environment);
  }

  private Seed seedRunningShell(Long environment, Long space, String cwd) {
    return seedRunningShell(environment, space, cwd, null);
  }

  private Seed seedRunningShell(Long environment, Long space, String cwd, String privateMarker) {
    return seedRunningShell(environment, space, cwd, privateMarker, ADMIN_ID, defaultAgentId());
  }

  private Long defaultAgentId() {
    return jdbc.queryForObject(
        "select id from agent where owner_user_id = ? and name = 'default-assistant'",
        Long.class,
        ADMIN_ID);
  }

  private Seed seedRunningShell(
      Long environment, Long space, String cwd, String privateMarker, Long actor, Long agentId) {
    Long sessionId = nextId();
    Long rootId = nextId();
    Long systemEntryId = privateMarker == null ? null : nextId();
    Long turnStartId = nextId();
    Long userEntryId = nextId();
    Long assistantId = nextId();
    Long threadId = nextId();
    Long invocationId = nextId();
    Long controlId = nextId();
    Long parentExecutionId = nextId();
    Long agentOwnerId =
        jdbc.queryForObject(
            "update agent set tools = '{shell}' where id = ? returning owner_user_id",
            Long.class,
            agentId);
    var defaultSettings = StoreTestSupport.branchSettings();
    var settings = new BranchSettings(agentId, defaultSettings.execution());
    var binding = shellBinding(environment, cwd);
    var now = StoreTestSupport.T1;
    var invocation =
        new ToolInvocation(
            invocationId,
            threadId,
            turnStartId,
            assistantId,
            0,
            new ToolCall("shell-call", "shell", "{}"),
            binding,
            ToolInvocationStatus.READY,
            0,
            null,
            null,
            null,
            now,
            now,
            null);
    UUID ownerLease = UUID.randomUUID();
    store.transaction(
        tx -> {
          tx.sessions().insert(StoreTestSupport.session(sessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(rootId, sessionId));
          Long turnStartParentId = rootId;
          if (systemEntryId != null) {
            tx.entries()
                .insert(
                    new Entry(
                        systemEntryId,
                        sessionId,
                        rootId,
                        new SystemPayload(
                            Map.of("agent", privateMarker), List.of(), List.of(), false),
                        now));
            turnStartParentId = systemEntryId;
          }
          var identity =
              new TurnIdentity(
                  controlId,
                  actor,
                  space,
                  new TurnIdentity.AgentRef(agentId, agentOwnerId, "builtin"),
                  new TurnIdentity.Placement(environment, actor, cwd),
                  List.of());
          var turnStart = new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, identity);
          tx.entries().insert(new Entry(turnStartId, sessionId, turnStartParentId, turnStart, now));
          var userPayload =
              new MessagePayload(
                  new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
                  null,
                  null);
          tx.entries().insert(new Entry(userEntryId, sessionId, turnStartId, userPayload, now));
          Long modelRef = nextId();
          ModelRequestSpec requestSpec =
              ModelRequestSpecTestSupport.spec(
                  ProviderType.OPENAI,
                  new ModelDescriptor(
                      nextId(),
                      modelRef,
                      "test-model",
                      Set.of(ModelInputModality.TEXT),
                      true,
                      false,
                      false,
                      false),
                  new ModelVariant("default", null, PromptCacheRetention.NONE, null),
                  1024,
                  "system",
                  List.of(binding),
                  List.of());
          ProviderResponse response =
              new ProviderResponse(
                  "assistant reply",
                  "",
                  List.of(new ProviderToolCall("shell-call", "shell", "{}")),
                  GenerationStopReason.COMPLETE,
                  new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
                  "req-1",
                  null,
                  null,
                  null);
          EntryPayload assistantPayload =
              new BuiltinHistoryPayloadMapper()
                  .assistantPayload(
                      response,
                      requestSpec.toolBindings(),
                      ModelSelection.model(modelRef, "default"),
                      now,
                      null);
          tx.entries()
              .insert(new Entry(assistantId, sessionId, userEntryId, assistantPayload, now));
          tx.threads()
              .insert(
                  StoreTestSupport.threadState(
                      threadId, sessionId, userEntryId, 1, 0, StoreTestSupport.T0, now));
          ModelInvocation model =
              new ModelInvocation(
                  nextId(),
                  threadId,
                  turnStartId,
                  userEntryId,
                  requestSpec,
                  ModelInvocationStatus.READY,
                  0,
                  null,
                  null,
                  null,
                  null,
                  List.of(),
                  now,
                  now,
                  null,
                  null);
          BuiltinStore models = tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class);
          models.insertModelInvocation(model);
          ModelInvocation running = model.markRunning(now);
          models.updateModelInvocation(running);
          ModelInvocation succeeded = running.succeed(response, null, now);
          models.updateModelInvocation(succeeded);
          models.updateModelInvocation(succeeded.attachResultEntry(assistantId, now));
          tx.threads()
              .update(
                  StoreTestSupport.threadState(
                          threadId, sessionId, userEntryId, 1, 0, StoreTestSupport.T0, now)
                      .advanceHead(assistantId, now));
          tx.tools().insert(List.of(invocation));
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, invocationId), EnvironmentId.of(environment));
          return null;
        });
    assertEquals(
        1,
        jdbc.update(
            """
            insert into space_session (workspace_mode, folder_id, space_id, session_id, position,
                                            environment_id, cwd, created_by_user_id)
            select 'EXISTING', null, g.id, ?,
                   (select count(*) from space_session s where s.space_id = g.id and s.folder_id is null), ?, ?, ?
            from space g where g.id = ?
            """,
            sessionId,
            environment,
            cwd,
            actor,
            space));
    return new Seed(
        sessionId, threadId, invocationId, controlId, parentExecutionId, ownerLease, cwd);
  }

  private ClaimedWork claimInvocation(Seed seed, UUID ownerNode) {
    return store.transaction(
        tx -> {
          var claim =
              tx.work()
                  .claimNext(
                      WorkTargetType.TOOL, seed.ownerLease(), Duration.ofMinutes(30), ownerNode)
                  .orElseThrow();
          assertEquals(new WorkTarget(WorkTargetType.TOOL, seed.invocationId()), claim.target());
          return claim;
        });
  }

  private void claimToolWork(Seed seed, Long environment) {
    UUID ownerNode =
        jdbc.queryForObject(
            "select cluster_node_id from environment_connection where environment_id = ?",
            UUID.class,
            environment);
    store.transaction(
        tx -> {
          tx.tools().lock(seed.invocationId()).orElseThrow();
          var invocation = tx.tools().find(seed.invocationId()).orElseThrow();
          var approved = invocation.markApprovalNotRequired(tx.now());
          tx.tools().update(List.of(approved));
          tx.tools().update(List.of(approved.markRunning(tx.now())));
          return null;
        });
    var claim = claimInvocation(seed, ownerNode);
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          ExecutionExitLedger.register(
              tx,
              seed.parentExecutionId(),
              seed.threadId(),
              seed.invocationId(),
              1,
              claim.leaseToken(),
              ExecutionExitKind.TOOL,
              null,
              null,
              tx.tools().find(seed.invocationId()).orElseThrow().turnStartEntryId());
          return null;
        });
  }

  private Long registerProcessPeer(Seed seed, EnvironmentId source) {
    // A new process needs a new execution ID; repeating an INVOKE ID replays its terminal frame.
    return store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          return ExecutionExitLedger.registerCapability(
                  tx,
                  nextId(),
                  seed.threadId(),
                  seed.invocationId(),
                  1,
                  seed.ownerLease(),
                  seed.parentExecutionId(),
                  source,
                  EnvironmentCapabilityIds.PROCESS_EXEC.value())
              .executionId();
        });
  }

  private CapabilityOutcome invokeProcessExec(
      EnvironmentId source,
      Path binary,
      Path sourceWorkdir,
      EnvironmentId target,
      Path workdir,
      Seed seed,
      String command)
      throws Exception {
    return invokeProcessExecAsync(source, binary, sourceWorkdir, target, workdir, seed, command)
        .get(100, TimeUnit.SECONDS);
  }

  private CompletableFuture<CapabilityOutcome> invokeProcessExecAsync(
      EnvironmentId source,
      Path binary,
      Path sourceWorkdir,
      EnvironmentId target,
      Path workdir,
      Seed seed,
      String command)
      throws Exception {
    return invokeCliProcessExecAsync(
        source,
        binary,
        sourceWorkdir,
        seed,
        registerProcessPeer(seed, source),
        envExecArgs(target, workdir, command));
  }

  private static String envExecArgs(EnvironmentId target, Path workdir, String command) {
    return "environment exec "
        + target
        + " --cwd "
        + shellQuote(workdir.toString())
        + " -- sh -c "
        + shellQuote(command);
  }

  private CapabilityOutcome invokeCliProcessExec(
      EnvironmentId environment, Path binary, Path workdir, Seed seed, String args)
      throws Exception {
    return invokeCliProcessExecAsync(
            environment, binary, workdir, seed, registerProcessPeer(seed, environment), args)
        .get(100, TimeUnit.SECONDS);
  }

  private CompletableFuture<CapabilityOutcome> invokeCliProcessExecAsync(
      EnvironmentId environment,
      Path binary,
      Path workdir,
      Seed seed,
      Long executionId,
      String args) {
    var request =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
            new EnvironmentCapabilityCall(
                executionId.toString(),
                mapper.writeValueAsString(
                    Map.of(
                        "command",
                        shellQuote(binary.toAbsolutePath().toString()) + " " + args,
                        "workdir",
                        workdir.toAbsolutePath().toString()))),
            Duration.ofSeconds(90),
            new Execution(executionId, seed.controlId(), seed.cwd()));
    var done = new CompletableFuture<CapabilityOutcome>();
    daemonServer.invoke(
        environment,
        request,
        new EnvironmentCapabilityExecutionListener() {
          @Override
          public void onComplete(EnvironmentCapabilityResult result) {
            done.complete(new CapabilityOutcome(result, null));
          }

          @Override
          public void onError(Throwable error) {
            done.complete(new CapabilityOutcome(null, error));
          }

          @Override
          public void onExitConfirmed() {}
        });
    return done;
  }

  private long countDirectories(Path path) throws IOException {
    try (var entries = Files.list(path)) {
      return entries.filter(Files::isDirectory).count();
    }
  }

  private CapabilityOutcome invokeEnvironmentCopy(
      EnvironmentId source,
      Path binary,
      Path sourceWorkdir,
      EnvironmentId from,
      EnvironmentId to,
      Path sourceFile,
      Path targetFile,
      Seed seed)
      throws Exception {
    String args =
        "--json environment copy --from "
            + from.value()
            + " --to "
            + to.value()
            + " --src "
            + shellQuote(sourceFile.toAbsolutePath().toString())
            + " --dst "
            + shellQuote(targetFile.toAbsolutePath().toString());
    return invokeCliProcessExec(source, binary, sourceWorkdir, seed, args);
  }

  private static String gatedCommand(Path started, Path release, String output) {
    return "printf x >> "
        + started.getFileName()
        + "; while [ ! -f "
        + release.getFileName()
        + " ]; do sleep 0.1; done; printf "
        + output;
  }

  private void awaitMarker(Path marker) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline && !Files.isRegularFile(marker)) {
      Thread.sleep(20);
    }
    assertTrue(Files.isRegularFile(marker), "remote command was not accepted before the timeout");
  }

  private RelayOpen awaitRelayOpen(ConcurrentLinkedQueue<RelayOpen> opens) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      RelayOpen open = opens.peek();
      if (open != null) {
        return open;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("expected target relay open was not observed before the timeout");
  }

  private Long awaitEnvironmentOperationId(Seed seed, String kind, EnvironmentId target)
      throws Exception {
    return awaitNewEnvironmentOperationId(seed, kind, target, Set.of());
  }

  private Long awaitNewEnvironmentOperationId(
      Seed seed, String kind, EnvironmentId target, Set<Long> priorOperations) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      List<Long> operations =
          environmentOperationIds(seed, kind).stream()
              .filter(operation -> !priorOperations.contains(operation))
              .toList();
      if (!operations.isEmpty()) {
        assertEquals(
            1, operations.size(), "execution must register one new " + kind + " operation");
        Long operation = operations.getFirst();
        assertEquals(
            target.value(),
            jdbc.queryForObject(
                "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
                Long.class,
                operation));
        return operation;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Studio did not register the " + kind + " operation");
  }

  private Set<Long> environmentOperationIds(Seed seed, String kind) {
    return Set.copyOf(
        jdbc.query(
            """
            select o.execution_id from harness_env_operation_exit o
            join harness_execution_exit f on f.execution_id = o.execution_id
            where f.parent_execution_id = ? and o.kind = ?
            """,
            (rs, rowNum) -> rs.getObject("execution_id", Long.class),
            seed.parentExecutionId(),
            kind));
  }

  private void captureReceiptReplies(
      EnvironmentId target, ConcurrentLinkedQueue<ReceiptReply> replies) {
    captureReceiptReplies(target, replies, () -> true);
  }

  private void captureReceiptReplies(
      EnvironmentId target,
      ConcurrentLinkedQueue<ReceiptReply> replies,
      BooleanSupplier probeAllowed) {
    hooks.queryReceipts.set(
        call -> {
          EnvironmentId environment = call.getArgument(0);
          EnvOperationReceiptQuery query = call.getArgument(3);
          if (target.equals(environment) && !probeAllowed.getAsBoolean()) {
            return Optional.empty();
          }
          @SuppressWarnings("unchecked")
          Optional<CompletableFuture<EnvOperationReceiptResult>> response =
              (Optional<CompletableFuture<EnvOperationReceiptResult>>) call.callRealMethod();
          if (target.equals(environment)) {
            response.ifPresent(
                future ->
                    future.thenAccept(
                        result -> replies.add(new ReceiptReply(query, result, null))));
          }
          return response;
        });
  }

  private ReceiptReply awaitReceiptReply(
      ConcurrentLinkedQueue<ReceiptReply> replies,
      Long operationId,
      Predicate<EnvOperationReceipt> outcomePredicate)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      for (ReceiptReply reply : replies) {
        for (EnvOperationReceipt receipt : reply.result().getReceiptsList()) {
          if (operationId.equals(receipt.getOperation().getOperationId())
              && outcomePredicate.test(receipt)) {
            return new ReceiptReply(reply.query(), reply.result(), receipt);
          }
        }
      }
      Thread.sleep(20);
    }
    throw new AssertionError("target did not return the expected receipt for " + operationId);
  }

  private void assertEventually(BooleanSupplier condition, String message) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    assertTrue(condition.getAsBoolean(), message);
  }

  private long acknowledgedRemoteCount(Seed seed, EnvironmentId environment) {
    return store.readSnapshot(
        tx ->
            tx.exits().loadRemote(seed.invocationId(), 1).stream()
                .filter(fact -> fact.capability() == null)
                .filter(fact -> environment.equals(fact.environmentId()))
                .filter(fact -> fact.state() == ExecutionExitState.REMOTE_ACKNOWLEDGED)
                .count());
  }

  private record RelayOpen(Long environmentId) {}

  private record ReceiptReply(
      EnvOperationReceiptQuery query,
      EnvOperationReceiptResult result,
      EnvOperationReceipt receipt) {}

  record CapabilityOutcome(EnvironmentCapabilityResult result, Throwable failure) {
    boolean error() {
      return failure != null || result.error();
    }

    String text() {
      if (failure != null) {
        return failure.getMessage();
      }
      return ((TextResultContent) result.contents().getFirst()).text();
    }

    void assertCapabilityFailure() {
      assertInstanceOf(EnvironmentCapabilityFailedException.class, failure);
    }
  }

  private ToolBinding shellBinding(Long environment, String cwd) {
    var descriptor =
        new ToolDescriptor(
            "shell",
            "shell",
            "shell",
            new InputSchema("arguments", Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(90));
    return new ToolBinding(
        new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
        EnvironmentSupport.REQUIRED,
        EnvironmentId.of(environment),
        "source",
        cwd);
  }

  private boolean hasAcknowledgedRemote(Seed seed, EnvironmentId environment) {
    return store.readSnapshot(
        tx ->
            tx.exits().loadRemote(seed.invocationId(), 1).stream()
                .anyMatch(
                    fact ->
                        environment.equals(fact.environmentId())
                            && fact.state() == ExecutionExitState.REMOTE_ACKNOWLEDGED));
  }

  private long remoteFactCount(Seed seed) {
    return store.readSnapshot(
        tx ->
            tx.exits().loadRemote(seed.invocationId(), 1).stream()
                .filter(fact -> fact.capability() == null)
                .count());
  }

  private void assertRemoteExit(Seed seed, EnvironmentId environment, ExecutionExitState expected)
      throws Exception {
    assertEventually(
        () ->
            store.readSnapshot(
                tx ->
                    tx.exits().loadRemote(seed.invocationId(), 1).stream()
                        .anyMatch(
                            fact ->
                                environment.equals(fact.environmentId())
                                    && fact.state() == expected)),
        "expected " + expected + " receipt for target " + environment);
  }

  private Long operationSource(Long operationId) {
    return envOperationLedger.find(operationId).orElseThrow().key().getSourceExecutionId();
  }

  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  private static boolean isWindows() {
    return System.getProperty("os.name").toLowerCase().contains("win");
  }

  private record Environment(EnvironmentId id, String version) {}

  private record Seed(
      Long sessionId,
      Long threadId,
      Long invocationId,
      Long controlId,
      Long parentExecutionId,
      UUID ownerLease,
      String cwd) {}

  private record DaemonProcess(Process process) implements AutoCloseable {
    @Override
    public void close() throws Exception {
      process.destroy();
      if (!process.waitFor(20, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "daemon process did not stop");
      }
    }
  }
}
