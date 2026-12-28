package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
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
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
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
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecOutcome;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.store.EnvOperationExitQueries;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.environment.FakeLanguageServer;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

/** Exercises scoped env commands through the real CLI, native process.exec, Studio, and Daemons. */
@Import(EnvironmentExecProcessIntegrationTest.HookConfiguration.class)
class EnvironmentExecProcessIntegrationTest extends WebPostgresTestSupport {

  private static final UUID ADMIN_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final String PASSWORD = "kkstudio";

  @LocalServerPort private int port;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private EnvironmentExecTestHooks hooks;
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
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private StudioAccountService accounts;
  @Autowired private JsonMapper mapper;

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
  void durableShellJobsUseRealDaemonResultsCancellationReattachAndAdmission(@TempDir Path temp)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    var admin = accounts.login("kkstudio", PASSWORD);
    var environment = createEnvironment(http, studio, admin.token(), "shell-jobs");
    UUID space = chatSpaces.create(ADMIN_ID, "shell-jobs").id();
    UUID agent =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            ADMIN_ID);
    chatSpaceShares.share(ADMIN_ID, space, AssetKind.ENVIRONMENT, environment.id().value());
    chatSpaceShares.share(ADMIN_ID, space, AssetKind.AGENT, agent);
    Path binary = DaemonBinary.build(DaemonBinary.repositoryRoot(), temp.resolve("kk-cli"));
    Path workdir = Files.createDirectory(temp.resolve("workspace"));
    Path cards = temp.resolve("cards");
    DaemonBinary.provisionCard(cards, bind(http, studio, admin.token(), environment));
    var disconnect = new AtomicReference<Runnable>();
    hooks.onAdmission.set((registration, close) -> disconnect.set(close));
    try (var daemon = startDaemon(binary, environment, cards, workdir)) {
      awaitReady(environment.id());
      Seed seed = seedRunningShell(environment.id().value(), space, workdir.toString());
      UUID success = startShellJob(seed, environment.id(), "printf shell-job-output", 30);
      JobReceipt succeeded = awaitReceipt(success, JobStatus.COMPLETED);
      assertTrue(succeeded.report().contains("shell-job-output"), succeeded.toString());
      assertNull(succeeded.error());
      UUID failed = startShellJob(seed, environment.id(), "echo before-failure; exit 7", 30);
      JobReceipt failure = awaitReceipt(failed, JobStatus.FAILED);
      // Daemon maps code=FAILED results to FAILED frames, preserving text rather than details.
      assertTrue(failure.error().contains("before-failure"), failure.toString());
      assertTrue(failure.error().contains("[Command exited with code 7.]"), failure.toString());
      UUID timeout = startShellJob(seed, environment.id(), "sleep 30", 1);
      awaitReceipt(timeout, JobStatus.TIMED_OUT);
      Path childFile = workdir.resolve("child.pid");
      Seed stoppedSeed =
          seedRunningShell(
              environment.id().value(),
              chatSpaces.create(ADMIN_ID, "stopped-shell").id(),
              workdir.toString());
      UUID cancelled =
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
      UUID reconnect =
          startShellJob(
              seed,
              environment.id(),
              "printf x >> reconnect-starts; sleep 2; printf reattached-output",
              30);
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
      assertTrue(
          awaitReceipt(reconnect, JobStatus.COMPLETED).report().contains("reattached-output"));
      assertEquals("x", Files.readString(workdir.resolve("reconnect-starts")));
      var handles = new ArrayList<EnvironmentCapabilityExecutionHandle>();
      var terminals = new CountDownLatch(64);
      try {
        for (int i = 0; i < 64; i++) {
          final int index = i;
          handles.add(
              capabilityTransport.invoke(
                  environment.id(),
                  new EnvironmentCapabilityExecutionRequest(
                      EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                      new EnvironmentCapabilityCall(
                          UUID.randomUUID().toString(),
                          mapper.writeValueAsString(
                              Map.of(
                                  "command",
                                  "touch slot-" + index + "; sleep 40",
                                  "workdir",
                                  workdir.toString()))),
                      Duration.ofSeconds(45),
                      new Execution(UUID.randomUUID(), seed.turnId(), seed.cwd())),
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
        UUID busy = startShellJob(seed, environment.id(), "printf must-not-run", 20);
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

  private UUID startShellJob(Seed seed, EnvironmentId environment, String command, int seconds) {
    UUID id =
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              UUID start =
                  jdbc.queryForObject(
                      "select id from harness_entry where session_id = ? and kind = 'TURN_START'",
                      UUID.class,
                      seed.sessionId());
              UUID jobId = tx.nextId();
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
    shellJobProcessor.process(claimShellJob());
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
  private JobReceipt awaitReceipt(UUID id, JobStatus status) throws Exception {
    assertEventually(() -> receipt(id).isPresent(), "shell job did not deliver its result");
    JobReceipt receipt = receipt(id).orElseThrow();
    assertEquals(status, receipt.status(), receipt.toString());
    return receipt;
  }

  private Optional<JobReceipt> receipt(UUID id) {
    return jdbc
        .queryForList(
            """
            select (case when c.applied_entry_id is null then c.payload else e.payload end) ->> 'job'
            from harness_thread_command c
            left join harness_entry e on e.id = c.applied_entry_id
            where c.idempotency_key = ? and c.kind = 'NOTIFICATION'
            """,
            String.class,
            id)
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
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            ADMIN_ID);
    UUID space = chatSpaces.create(ADMIN_ID, "exit-retention-" + UUID.randomUUID()).id();
    chatSpaceShares.share(ADMIN_ID, space, AssetKind.ENVIRONMENT, source.id().value());
    chatSpaceShares.share(ADMIN_ID, space, AssetKind.AGENT, agentId);

    Path binary =
        DaemonBinary.build(
            DaemonBinary.repositoryRoot(), temp.resolve("kk-cli" + (isWindows() ? ".exe" : "")));
    Path sourceWorkdir = Files.createDirectory(temp.resolve("source-workspace"));
    Path cardRoot = temp.resolve("cards");
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), source));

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
                              source.id().value(),
                              "cwd",
                              sourceWorkdir.toString(),
                              "workspaceMode",
                              "EXISTING",
                              "agentId",
                              agentId,
                              "contents",
                              List.of(
                                  Map.of(
                                      "type", "TEXT", "text", "Keep this accepted turn open."))))));
      HttpResponse<String> sessionResponse =
          http.send(sessionRequest.build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, sessionResponse.statusCode(), sessionResponse.body());
      var sessionJson = mapper.readTree(sessionResponse.body());
      UUID sessionId = UUID.fromString(sessionJson.path("sessionId").asText());
      UUID threadId = UUID.fromString(sessionJson.path("threadId").asText());
      assertFalse(sessionJson.path("initialCommandId").isNull());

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

      UUID turnStartEntryId =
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

      UUID invocationId = UUID.randomUUID();
      UUID parentExecutionId = UUID.randomUUID();
      UUID remoteExecutionId = UUID.randomUUID();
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
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), fixtureSource));
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), fixtureTarget));
    DaemonBinary.provisionCard(
        cardRoot, bind(http, studio, outsiderLogin.token(), crossSpaceTarget));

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

      UUID space = chatSpaces.create(ADMIN_ID, "env-exec-" + UUID.randomUUID()).id();
      Seed seed = seedRunningShell(fixtureSource.id().value(), space);
      claimToolWork(seed, fixtureSource.id().value());
      registerExecution(seed, fixtureSource.id().value());

      var preStartReplies = new ConcurrentLinkedQueue<ReceiptReply>();
      captureReceiptReplies(fixtureTarget.id(), preStartReplies);
      var receiptReconciliationRan = new AtomicBoolean();
      // Reconcile the registered operation before the first real exec grant is issued.
      doAnswer(
              call -> {
                UUID executionId = call.getArgument(0);
                UUID targetId = call.getArgument(1);
                if (seed.remoteId().equals(executionId)
                    && fixtureTarget.id().value().equals(targetId)
                    && receiptReconciliationRan.compareAndSet(false, true)) {
                  UUID operationId = call.getArgument(2);
                  assertTrue(
                      envOperationLedger.find(operationId).isPresent(),
                      "the exec operation must be registered before reconciliation");
                  new EnvOperationExitQueries(
                          nodeInstanceId, envOperationLedger, daemonServer, Runnable::run)
                      .reconcile(fixtureTarget.id());
                  ReceiptReply reply =
                      awaitReceiptReply(
                          preStartReplies, operationId.toString(), EnvOperationReceipt::hasExec);
                  assertEquals(ExecOutcome.State.UNKNOWN, reply.receipt().getExec().getState());
                  assertFalse(
                      reply.query().getSettleOperationIdsList().contains(operationId.toString()));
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
      assertTrue(output.contains("7"), output);
      assertEquals(List.of("ran"), Files.readAllLines(failureMarker));
      assertEquals(fixtureTarget.id().value(), awaitRelayOpen(relayOpens).environmentId());
      assertRemoteExit(seed, fixtureTarget.id(), ExecutionExitState.REMOTE_ACKNOWLEDGED);
      assertEquals(
          7L,
          jdbc.queryForObject(
              "select exit_code from harness_env_operation_exit where source_execution_id = ? and kind = 'EXEC'",
              Long.class,
              seed.remoteId()));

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

      UUID stopSpace = chatSpaces.create(ADMIN_ID, "env-exec-stop-" + UUID.randomUUID()).id();
      Seed stopSeed = seedRunningShell(fixtureSource.id().value(), stopSpace);
      claimToolWork(stopSeed, fixtureSource.id().value());
      registerExecution(stopSeed, fixtureSource.id().value());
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
      UUID startOperationId = awaitEnvironmentOperationId(stopSeed, "EXEC", fixtureTarget.id());
      awaitReceiptReply(
          receiptReplies,
          startOperationId.toString(),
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
              startOperationId.toString(),
              receipt ->
                  receipt.hasExec() && receipt.getExec().getState().name().equals("TERMINATED"));
      assertTrue(
          execReceipt.query().getOperationsList().stream()
              .anyMatch(
                  key ->
                      startOperationId.toString().equals(key.getOperationId())
                          && stopSeed.remoteId().toString().equals(key.getSourceExecutionId())
                          && stopSeed.turnId().toString().equals(key.getTurnId())));
      assertEquals(execReceipt.query().getRequestId(), execReceipt.result().getRequestId());
      assertEquals(
          startOperationId.toString(), execReceipt.receipt().getOperation().getOperationId());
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
      assertFalse(denied.text().contains("must-not-run"));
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
      assertTrue(invalidWorkdir.text().contains("invalid execution command arguments"));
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
      String operationId = receipt.path("operationId").asText();
      assertEquals(operationId, UUID.fromString(operationId).toString());
      assertEquals("COMPLETE", receipt.path("status").asText(), copied.text());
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
      String localOperationId = mapper.readTree(localPublish.text()).path("operationId").asText();
      assertCopyAcknowledged(seed, fixtureSource.id(), localOperationId);
      assertEquals(
          fixtureSource.id().value(),
          jdbc.queryForObject(
              "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
              UUID.class,
              UUID.fromString(localOperationId)));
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

      long remoteCountBeforeInactive = remoteFactCount(seed);
      long inactiveThreadVersion =
          store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
      runtime.stopTurn(
          TurnControlCommands.stop(
              runtime, new StopCommand(seed.threadId(), UUID.randomUUID(), inactiveThreadVersion)));
      CapabilityOutcome inactive =
          invokeProcessExec(
              fixtureSource.id(),
              binary,
              sourceWorkdir,
              fixtureTarget.id(),
              targetWorkdir,
              seed,
              "printf 'inactive-must-not-run\\n'");
      assertTrue(inactive.error(), "a stopped source execution must no longer be authorized");
      inactive.assertCapabilityFailure();
      assertFalse(inactive.text().contains("inactive-must-not-run"));
      assertEquals(
          remoteCountBeforeInactive,
          remoteFactCount(seed),
          "inactive execution must be denied before creating a child execution fact");

      // A completed local publish remains complete, while Stop races a later publish's final
      // authorization after the real preliminary execution lookup has already succeeded.
      UUID publishSpace = chatSpaces.create(ADMIN_ID, "env-exec-publish-" + UUID.randomUUID()).id();
      Seed publishSeed = seedRunningShell(fixtureSource.id().value(), publishSpace);
      claimToolWork(publishSeed, fixtureSource.id().value());
      registerExecution(publishSeed, fixtureSource.id().value());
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
      String publishedOperationId = mapper.readTree(published.text()).path("operationId").asText();
      assertCopyAcknowledged(publishSeed, fixtureSource.id(), publishedOperationId);
      assertEquals(
          "COMPLETE",
          jdbc.queryForObject(
              "select outcome from harness_env_operation_exit where execution_id = ?",
              String.class,
              UUID.fromString(publishedOperationId)));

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
                            .remoteId()
                            .toString()
                            .equals(executionCall.getExecution().getExecutionId());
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
              UUID.fromString(publishedOperationId)),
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
      UUID revokedSpace = chatSpaces.create(ADMIN_ID, "env-exec-revoked-" + UUID.randomUUID()).id();
      Seed revokedSeed = seedRunningShell(fixtureSource.id().value(), revokedSpace);
      claimToolWork(revokedSeed, fixtureSource.id().value());
      registerExecution(revokedSeed, fixtureSource.id().value());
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
      UUID revokedOperation = awaitEnvironmentOperationId(revokedSeed, "EXEC", fixtureTarget.id());
      String revokedId = revokedOperation.toString();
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
          revokedId,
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
  void realCliSessionExportPublishesOnlyVisibleHistoryAndRejectsCrossSpace(@TempDir Path temp)
      throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    StudioAccountService.Login admin = accounts.login("kkstudio", PASSWORD);
    Environment environment = createEnvironment(http, studio, admin.token(), "session-export");
    Path binary =
        DaemonBinary.build(
            DaemonBinary.repositoryRoot(), temp.resolve("kk-cli" + (isWindows() ? ".exe" : "")));
    String privateMarker = "PRIVATE-SESSION-EXPORT-CWD-" + UUID.randomUUID();
    Path workdir = Files.createDirectory(temp.resolve("session-export-" + privateMarker));
    Path cardRoot = temp.resolve("cards");
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), environment));

    try (DaemonProcess daemon = startDaemon(binary, environment, cardRoot, workdir)) {
      awaitReady(environment.id());

      UUID space = chatSpaces.create(ADMIN_ID, "session-export-" + UUID.randomUUID()).id();
      Seed seed =
          seedRunningShell(environment.id().value(), space, workdir.toString(), privateMarker);
      claimToolWork(seed, environment.id().value());
      registerExecution(seed, environment.id().value());

      UUID otherSpace =
          chatSpaces.create(ADMIN_ID, "session-export-other-" + UUID.randomUUID()).id();
      Seed otherSpaceSeed =
          seedRunningShell(environment.id().value(), otherSpace, workdir.toString());
      CapabilityOutcome exported =
          invokeCliProcessExec(
              environment.id(), binary, workdir, seed, "session export " + seed.sessionId());
      assertFalse(exported.error(), exported.text());
      JsonNode receipt = mapper.readTree(exported.text());
      String returnedPath = receipt.path("path").asText();
      assertFalse(returnedPath.isBlank(), exported.text());
      Path exportPath = Path.of(returnedPath).toAbsolutePath().normalize();
      Path managedTemp =
          workdir.resolve(".kk-studio/temp").resolve(environment.id().value().toString());
      assertEquals(managedTemp, exportPath.getParent().getParent(), returnedPath);
      UUID receiptId = UUID.fromString(exportPath.getParent().getFileName().toString());
      assertEquals(receiptId.toString(), exportPath.getParent().getFileName().toString());
      assertEquals(
          "session-" + seed.sessionId() + "-history.md", exportPath.getFileName().toString());
      assertTrue(Files.isRegularFile(exportPath), returnedPath);
      byte[] exportedBytes = Files.readAllBytes(exportPath);
      String exportedText = new String(exportedBytes, StandardCharsets.UTF_8);
      assertTrue(exportedText.contains("hello"), exportedText);
      assertTrue(exportedText.contains("Tool: shell"), exportedText);
      assertTrue(exportedText.contains("assistant reply"), exportedText);
      assertFalse(exportedText.contains(privateMarker), exportedText);

      long publishedReceipts = countDirectories(managedTemp);
      CapabilityOutcome denied =
          invokeCliProcessExec(
              environment.id(),
              binary,
              workdir,
              seed,
              "session export " + otherSpaceSeed.sessionId());
      assertTrue(denied.error(), "a session in another Chat Space must be rejected");
      denied.assertCapabilityFailure();
      assertEquals(publishedReceipts, countDirectories(managedTemp));
    }
  }

  // A model reaches language servers through kk-cli in its shell.
  @Test
  void shellQueriesTheConfiguredLanguageServer(@TempDir Path temp) throws Exception {
    URI studio = URI.create("http://127.0.0.1:" + port);
    HttpClient http = HttpClient.newHttpClient();
    var admin = accounts.login("kkstudio", PASSWORD);
    Path workdir = Files.createDirectory(temp.resolve("workspace"));
    Path source =
        Files.writeString(workdir.resolve("Sample.java"), "class Sample {\n  int a;\n}\n");
    var languageServer = new FakeLanguageServer(temp, nodeExecutable());
    Environment environment =
        createEnvironment(http, studio, admin.token(), "shell-lsp", languageServer.daemonConfig());
    Path binary =
        DaemonBinary.build(
            DaemonBinary.repositoryRoot(), temp.resolve("kk-cli" + (isWindows() ? ".exe" : "")));
    Path cardRoot = temp.resolve("cards");
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), environment));

    try (DaemonProcess daemon = startDaemon(binary, environment, cardRoot, workdir)) {
      awaitCapabilities(environment.id(), EnvironmentCapabilityIds.PROCESS_EXEC.value(), "lsp");
      UUID space = chatSpaces.create(ADMIN_ID, "shell-lsp-" + UUID.randomUUID()).id();
      Seed seed = seedRunningShell(environment.id().value(), space, workdir.toString());
      claimToolWork(seed, environment.id().value());
      registerExecution(seed, environment.id().value());

      CapabilityOutcome outcome =
          invokeCliProcessExec(
              environment.id(), binary, workdir, seed, "lsp goto-definition Sample.java 2 7");

      assertFalse(outcome.error(), outcome.text());
      assertEquals(source.toRealPath() + ":2:7", outcome.text().strip());
      assertEquals(List.of("1:6"), languageServer.queries());
    }
  }

  private static Path nodeExecutable() {
    return Arrays.stream(System.getenv("PATH").split(File.pathSeparator))
        .map(directory -> Path.of(directory, "node"))
        .filter(Files::isExecutable)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("node must be on PATH"));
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
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), source));
    DaemonBinary.provisionCard(cardRoot, bind(http, studio, admin.token(), target));

    var receiptReplies = new ConcurrentLinkedQueue<ReceiptReply>();
    captureReceiptReplies(target.id(), receiptReplies);

    try (DaemonProcess sourceProcess = startDaemon(binary, source, cardRoot, sourceWorkdir);
        DaemonProcess targetProcess = startDaemon(targetBinary, target, cardRoot, targetWorkdir)) {
      awaitReady(source.id());
      awaitReady(target.id());
      UUID space = chatSpaces.create(ADMIN_ID, "env-copy-fault-" + UUID.randomUUID()).id();
      Seed seed = seedRunningShell(source.id().value(), space);
      claimToolWork(seed, source.id().value());
      registerExecution(seed, source.id().value());
      String contents = "the original source bytes\n";
      Path sourceFile = Files.writeString(sourceWorkdir.resolve("source.bin"), contents);

      // A same-size corruption must reach the target's digest check, not its size check.
      Set<UUID> priorOperations = environmentOperationIds(seed, "COPY");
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
      UUID rejectedOperation =
          awaitNewEnvironmentOperationId(seed, "COPY", target.id(), priorOperations);
      assertCopyAcknowledged(seed, target.id(), rejectedOperation.toString());

      // The target suppresses only the original terminal response, after publication.
      Set<UUID> rejectedAndPriorOperations = environmentOperationIds(seed, "COPY");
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
      String operationId = receipt.path("operationId").asText();
      assertEquals(operationId, UUID.fromString(operationId).toString());
      assertEquals("COMPLETE", receipt.path("status").asText());
      assertEquals(
          operationId,
          awaitNewEnvironmentOperationId(seed, "COPY", target.id(), rejectedAndPriorOperations)
              .toString());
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
                          && seed.remoteId().toString().equals(key.getSourceExecutionId())
                          && seed.turnId().toString().equals(key.getTurnId())));
      assertEquals(copyReceipt.query().getRequestId(), copyReceipt.result().getRequestId());
      assertEquals(operationId, copyReceipt.receipt().getOperation().getOperationId());
      assertEquals(EnvOperationKey.Kind.COPY, copyReceipt.receipt().getOperation().getKind());
      assertEventually(
          () ->
              jdbc.queryForObject(
                      "select outcome from harness_env_operation_exit where execution_id = ?",
                      String.class,
                      UUID.fromString(operationId))
                  .equals("COMPLETE"),
          "Studio did not settle the target COMPLETE copy receipt");
      assertEquals(
          List.of(operationId),
          Files.readAllLines(targetWorkdir.resolve("lost-receipt.bin.publications")));
      assertEquals(contents, Files.readString(published));
      assertEquals(contents, Files.readString(sourceFile));
      assertEquals(List.of(), CopyStagingFiles.of(targetWorkdir.resolve("lost-receipt.bin")));
      assertEquals(
          target.id().value(),
          jdbc.queryForObject(
              "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
              UUID.class,
              UUID.fromString(operationId)));
      assertCopyAcknowledged(seed, target.id(), operationId);
    }
  }

  private void assertCopyAcknowledged(Seed seed, EnvironmentId target, String operationId)
      throws Exception {
    UUID id = UUID.fromString(operationId);
    assertEventually(
        () ->
            store.readSnapshot(tx -> tx.exits().find(id).orElseThrow().state())
                == ExecutionExitState.REMOTE_ACKNOWLEDGED,
        "Studio did not settle copy " + operationId);
    var fact = store.readSnapshot(tx -> tx.exits().find(id).orElseThrow());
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
        "outcomes.FinishCopy(grant.GetExecutionId(), grant.GetTurnId(), reference, status)\n"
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
                        + "\n\t\tif copyFaultBeforeResult(grant.GetWritePath(), reference, stream, status) { return }"));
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
            controlSource.replace(
                controlOutcome,
                "EnvOperationReceipt_Copy{Copy: copyFaultControlOutcome(operation.OperationId, outcome)}"));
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

  private Environment createEnvironment(HttpClient http, URI studio, String token, String name)
      throws Exception {
    return createEnvironment(http, studio, token, name, Map.of());
  }

  private Environment createEnvironment(
      HttpClient http, URI studio, String token, String name, Map<String, Object> daemonConfig)
      throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(studio.resolve("/api/platform/environments"))
            .timeout(Duration.ofSeconds(15))
            .header("Origin", studio.toString())
            .header("Cookie", StudioBrowserSession.COOKIE + "=" + token)
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(Map.of("name", name, "daemonConfig", daemonConfig))))
            .build();
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(201, response.statusCode(), response.body());
    var json = mapper.readTree(response.body());
    return new Environment(
        EnvironmentId.parse(json.path("id").asText()), json.path("version").asText());
  }

  private DaemonBinary.BoundCard bind(
      HttpClient http, URI studio, String token, Environment environment) throws Exception {
    return DaemonBinary.bind(
        http,
        studio,
        StudioBrowserSession.COOKIE + "=" + token,
        environment.id().value().toString(),
        environment.version());
  }

  private DaemonProcess startDaemon(
      Path binary, Environment environment, Path cardRoot, Path workdir) throws IOException {
    ProcessBuilder builder =
        new ProcessBuilder(
            binary.toString(),
            "daemon",
            "start",
            environment.id().value().toString(),
            "--card-root",
            cardRoot.toAbsolutePath().toString());
    builder.directory(workdir.toFile());
    builder.environment().put("HOME", workdir.toString());
    builder.environment().put("USERPROFILE", workdir.toString());
    builder.environment().remove("GODEBUG");
    Path log = workdir.resolve("daemon.log");
    builder.redirectErrorStream(true).redirectOutput(log.toFile());
    return new DaemonProcess(builder.start());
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

  private Seed seedRunningShell(UUID environment, UUID space) {
    return seedRunningShell(environment, space, "/workspace");
  }

  private Seed seedRunningShell(UUID environment, UUID space, String cwd) {
    return seedRunningShell(environment, space, cwd, null);
  }

  private Seed seedRunningShell(UUID environment, UUID space, String cwd, String privateMarker) {
    UUID sessionId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    UUID systemEntryId = privateMarker == null ? null : UUID.randomUUID();
    UUID turnStartId = UUID.randomUUID();
    UUID userEntryId = UUID.randomUUID();
    UUID assistantId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    UUID turnId = UUID.randomUUID();
    UUID parentExecutionId = UUID.randomUUID();
    UUID remoteId = UUID.randomUUID();
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            ADMIN_ID);
    UUID agentOwnerId =
        jdbc.queryForObject("select owner_user_id from agent where id = ?", UUID.class, agentId);
    var defaultSettings = StoreTestSupport.branchSettings();
    var settings = new BranchSettings(agentId, defaultSettings.execution());
    var binding = shellBinding(environment);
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
            now);
    UUID ownerLease = UUID.randomUUID();
    store.transaction(
        tx -> {
          tx.sessions().insert(StoreTestSupport.session(sessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(rootId, sessionId));
          UUID turnStartParentId = rootId;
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
                  turnId,
                  ADMIN_ID,
                  space,
                  new TurnIdentity.AgentRef(agentId, agentOwnerId, "builtin"),
                  new TurnIdentity.Placement(environment, ADMIN_ID, cwd),
                  List.of(),
                  userEntryId,
                  tx.freezeAuthorizationEpoch());
          var turnStart =
              new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, null, identity);
          tx.entries().insert(new Entry(turnStartId, sessionId, turnStartParentId, turnStart, now));
          var userPayload =
              new MessagePayload(
                  new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
                  null,
                  null);
          tx.entries().insert(new Entry(userEntryId, sessionId, turnStartId, userPayload, now));
          String modelName = new FrozenModelIdentity(agentOwnerId, UUID.randomUUID()).encode();
          ModelRequestSpec requestSpec =
              ModelRequestSpecTestSupport.spec(
                  ProviderType.OPENAI,
                  new ModelDescriptor(
                      new FrozenModelIdentity(agentOwnerId, UUID.randomUUID()).encode(),
                      modelName,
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
                      ModelSelection.model(modelName, "default"),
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
                  UUID.randomUUID(),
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
    jdbc.update(
        "insert into chat_space_session (workspace_mode, space_id, session_id, position, environment_id, cwd, created_by_user_id) values ('EXISTING',?, ?, 0, ?, ?, ?)",
        space,
        sessionId,
        environment,
        cwd,
        ADMIN_ID);
    return new Seed(
        sessionId, threadId, invocationId, turnId, parentExecutionId, remoteId, ownerLease, cwd);
  }

  private void claimToolWork(Seed seed, UUID environment) {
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
    var claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.TOOL,
                            seed.ownerLease(),
                            Duration.ofMinutes(30),
                            ownerNode))
            .orElseThrow();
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
          ExecutionExitLedger.register(
              tx,
              seed.remoteId(),
              seed.threadId(),
              seed.invocationId(),
              1,
              claim.leaseToken(),
              ExecutionExitKind.REMOTE,
              seed.parentExecutionId(),
              EnvironmentId.of(environment));
          return null;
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
    var execution = new Execution(seed.remoteId(), seed.turnId(), seed.cwd());
    var request =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
            new EnvironmentCapabilityCall(
                UUID.randomUUID().toString(),
                mapper.writeValueAsString(
                    Map.of(
                        "command",
                        shellQuote(binary.toAbsolutePath().toString())
                            + " env exec --env "
                            + target.value()
                            + " --workdir "
                            + shellQuote(workdir.toString())
                            + " -- sh -c "
                            + shellQuote(command),
                        "workdir",
                        sourceWorkdir.toAbsolutePath().toString()))),
            Duration.ofSeconds(90),
            execution);
    var done = new CompletableFuture<CapabilityOutcome>();
    daemonServer.invoke(
        source,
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

  private CapabilityOutcome invokeCliProcessExec(
      EnvironmentId environment, Path binary, Path workdir, Seed seed, String args)
      throws Exception {
    var request =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
            new EnvironmentCapabilityCall(
                UUID.randomUUID().toString(),
                mapper.writeValueAsString(
                    Map.of(
                        "command",
                        shellQuote(binary.toAbsolutePath().toString()) + " " + args,
                        "workdir",
                        workdir.toAbsolutePath().toString()))),
            Duration.ofSeconds(90),
            new Execution(seed.remoteId(), seed.turnId(), seed.cwd()));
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
    return done.get(100, TimeUnit.SECONDS);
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
    String command =
        shellQuote(binary.toAbsolutePath().toString())
            + " env cp --from "
            + from.value()
            + " --to "
            + to.value()
            + " "
            + shellQuote(sourceFile.toAbsolutePath().toString())
            + " "
            + shellQuote(targetFile.toAbsolutePath().toString());
    var execution = new Execution(seed.remoteId(), seed.turnId(), seed.cwd());
    var request =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
            new EnvironmentCapabilityCall(
                UUID.randomUUID().toString(),
                mapper.writeValueAsString(
                    Map.of(
                        "command", command, "workdir", sourceWorkdir.toAbsolutePath().toString()))),
            Duration.ofSeconds(90),
            execution);
    var done = new CompletableFuture<CapabilityOutcome>();
    daemonServer.invoke(
        source,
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
    return done.get(100, TimeUnit.SECONDS);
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

  private UUID awaitEnvironmentOperationId(Seed seed, String kind, EnvironmentId target)
      throws Exception {
    return awaitNewEnvironmentOperationId(seed, kind, target, Set.of());
  }

  private UUID awaitNewEnvironmentOperationId(
      Seed seed, String kind, EnvironmentId target, Set<UUID> priorOperations) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      List<UUID> operations =
          environmentOperationIds(seed, kind).stream()
              .filter(operation -> !priorOperations.contains(operation))
              .toList();
      if (!operations.isEmpty()) {
        assertEquals(
            1, operations.size(), "execution must register one new " + kind + " operation");
        UUID operation = operations.getFirst();
        assertEquals(
            target.value(),
            jdbc.queryForObject(
                "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
                UUID.class,
                operation));
        return operation;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Studio did not register the " + kind + " operation");
  }

  private Set<UUID> environmentOperationIds(Seed seed, String kind) {
    return Set.copyOf(
        jdbc.query(
            "select execution_id from harness_env_operation_exit where source_execution_id = ? and kind = ?",
            (rs, rowNum) -> rs.getObject("execution_id", UUID.class),
            seed.remoteId(),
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
      String operationId,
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
                .filter(fact -> environment.equals(fact.environmentId()))
                .filter(fact -> fact.state() == ExecutionExitState.REMOTE_ACKNOWLEDGED)
                .count());
  }

  private record RelayOpen(UUID environmentId) {}

  private record ReceiptReply(
      EnvOperationReceiptQuery query,
      EnvOperationReceiptResult result,
      EnvOperationReceipt receipt) {}

  private record CapabilityOutcome(EnvironmentCapabilityResult result, Throwable failure) {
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

  private ToolBinding shellBinding(UUID environment) {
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
        (EnvironmentId.of(environment)) == null ? null : "/workspace");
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
    return store.readSnapshot(tx -> tx.exits().loadRemote(seed.invocationId(), 1).size());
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

  private void registerExecution(Seed seed, UUID environment) {
    var fact = store.readSnapshot(tx -> tx.exits().find(seed.remoteId()).orElseThrow());
    assertEquals(environment, fact.environmentId().value());
    assertEquals(seed.parentExecutionId(), fact.parentExecutionId());
  }

  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  private static boolean isWindows() {
    return System.getProperty("os.name").toLowerCase().contains("win");
  }

  private record Environment(EnvironmentId id, String version) {}

  private record Seed(
      UUID sessionId,
      UUID threadId,
      UUID invocationId,
      UUID turnId,
      UUID parentExecutionId,
      UUID remoteId,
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
