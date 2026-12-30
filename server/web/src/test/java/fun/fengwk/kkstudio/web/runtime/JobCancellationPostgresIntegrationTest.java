package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.requireJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.requireJoinReceipt;
import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 单 Job 取消：真实 PostgreSQL、Runtime、Processor 与受控模型。 */
@Import(ThreadJoinDelegationPostgresIntegrationTest.EchoModelGatewayConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class JobCancellationPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final long AWAIT_SECONDS = 60;
  @LocalServerPort private int port;
  @Autowired private SystemSettingsService systemSettings;
  @Autowired private EchoModelGateway echoGateway;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private EnvironmentHostQueries hostQueries;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private AgentRuntimeReader agentSnapshots;
  @Autowired private AgentService agents;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private PlatformTransactionManager transactionManager;
  private AgentRuntime frozenAgent;
  private final List<HarnessWorkDispatcher> testDispatchers = new ArrayList<>();
  private final List<ExecutorService> testExecutors = new ArrayList<>();

  @BeforeEach
  void freezeFixtureAgent() {
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id=1 and name='default-assistant'", Long.class);
    frozenAgent =
        new TransactionTemplate(transactionManager)
            .execute(status -> agentSnapshots.resolve(agentId, null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"SINGLE", "PAIR", "RUNNING", "COMPLETED", "NESTED", "RESUME", "TOOL"})
  void cancelsOnlyTheSelectedJobAndReplaysWithoutChangingHistory(String mode) throws Exception {
    boolean nested = mode.equals("NESTED") || mode.equals("TOOL");
    Long owner = frozenAgent.ownerId();
    if (nested) {
      var current = systemSettings.get();
      SystemSettingsUpdateDTO update = new SystemSettingsUpdateDTO();
      update.setExpectedVersion(current.getVersion());
      update.setTool(current.getTool());
      update.setAiRuntime(current.getAiRuntime());
      update.setEnvironment(current.getEnvironment());
      update.setBackendNetwork(current.getBackendNetwork());
      update.setStorageMedia(current.getStorageMedia());
      update.setMux(current.getMux());
      update.setAdvanced(current.getAdvanced());
      update.getAiRuntime().setSubagentMaxDepth(3);
      systemSettings.update(update);
    }
    AgentDTO leaf =
        nested ? agents.createAgent(owner, builtinAgent("async-leaf", List.of())) : null;
    AgentCreateDTO workerConfig =
        builtinAgent("async-worker", nested ? List.of(leaf.getId()) : List.of());
    if (nested) {
      workerConfig.setTools(List.of("task"));
    }
    AgentDTO worker = agents.createAgent(owner, workerConfig);
    AgentCreateDTO parentConfig = builtinAgent("async-parent", List.of(worker.getId()));
    parentConfig.setTools(List.of("task"));
    AgentDTO coordinator = agents.createAgent(owner, parentConfig);
    frozenAgent = resolveAgent(coordinator.getId());
    boolean pair = mode.equals("PAIR");
    String heldPrompt = "controlled background report";
    String childPrompt = nested ? "ASYNC_TASK|" + leaf.getName() + "|" + heldPrompt : heldPrompt;
    echoGateway.hold(heldPrompt);
    String secondPrompt = "second background report";
    if (pair) {
      echoGateway.hold(secondPrompt);
    }
    String rootPrompt =
        pair
            ? "ASYNC_PAIR|" + worker.getName() + "|" + heldPrompt + "|" + secondPrompt
            : "ASYNC_TASK|" + worker.getName() + "|" + childPrompt;
    if (mode.equals("RUNNING")) {
      echoGateway.hold("reply:" + rootPrompt);
    }
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation -> Optional.of(new HostStamp(invocation.getArgument(0), new UUID(0, 1))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    CountDownLatch toolEntered = new CountDownLatch(1);
    CountDownLatch toolGate = new CountDownLatch(1);
    AtomicBoolean interruptedTool = new AtomicBoolean();
    AtomicBoolean gated = new AtomicBoolean();
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenAnswer(
            invocation -> {
              if (mode.equals("TOOL")
                  && echoGateway.started(childPrompt)
                  && gated.compareAndSet(false, true)) {
                toolEntered.countDown();
                try {
                  assertTrue(toolGate.await(AWAIT_SECONDS, TimeUnit.SECONDS));
                } catch (InterruptedException cancelled) {
                  interruptedTool.set(true);
                  Thread.currentThread().interrupt();
                  throw cancelled;
                }
              }
              return HostAgentContext.EMPTY;
            });
    var space = chatSpaces.create(owner, "async production task");
    Long environmentId = nextId();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, config) values (?, ?, ?, repeat('a',64), '{}'::jsonb)",
        environmentId,
        owner,
        "async-environment");
    Long parentId =
        sessionCreation
            .create(
                owner,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Async task",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    coordinator.getId(),
                    List.of(new HarnessUserMessageContentDTO.TextDTO(rootPrompt))))
            .threadId();
    try {
      startTestDispatcher();
      if (mode.equals("TOOL")) {
        assertTrue(toolEntered.await(AWAIT_SECONDS, TimeUnit.SECONDS));
      } else {
        awaitTrue(() -> echoGateway.started(heldPrompt), "child generation starts");
      }
      awaitTrue(
          () ->
              mode.equals("RUNNING")
                  ? echoGateway.started("reply:" + rootPrompt)
                  : runtime.getThreadSnapshot(parentId).runtimeStatus()
                      == ThreadRuntimeStatus.WAITING,
          "parent reaches boundary");
      Long jobId =
          jdbc.queryForObject(
              "select invocation_id from harness_thread_join where parent_thread_id = ? order by tool_call_id limit 1",
              Long.class,
              parentId);
      var job = requireJoin(store, jobId);
      if (mode.equals("NESTED")) {
        awaitTrue(
            () ->
                runtime.getThreadSnapshot(job.childThreadId()).runtimeStatus()
                    == ThreadRuntimeStatus.WAITING,
            "middle task only waits for its own child");
      }
      var identity = TurnControlCommands.identity(runtime, parentId);
      assertThrows(
          DomainException.class,
          () ->
              runtime.cancelJob(
                  parentId, JobSource.KK, jobId.toString(), nextId(), identity.controlId()));
      assertThrows(
          DomainException.class,
          () -> runtime.cancelJob(parentId, JobSource.KK, jobId.toString(), owner, nextId()));
      assertThrows(
          DomainException.class,
          () ->
              runtime.cancelJob(
                  job.childThreadId(),
                  JobSource.KK,
                  jobId.toString(),
                  owner,
                  identity.controlId()));
      if (mode.equals("COMPLETED")) {
        echoGateway.release(heldPrompt);
        awaitTrue(() -> requireJoin(store, jobId).matched(), "completion wins");
      }
      int calls = echoGateway.calls();
      if (mode.equals("SINGLE")) {
        String control = "\"controlId\":\"" + identity.controlId() + "\"";
        cancelHttp(parentId, "opaque-native-id", "{\"source\":\"NATIVE\"," + control + "}", 404);
        cancelHttp(parentId, jobId.toString(), "{\"source\":\"NATIVE\"," + control + "}", 404);
        cancelHttp(parentId, "opaque-native-id", "{\"source\":\"KK\"," + control + "}", 400);
        cancelHttp(parentId, jobId.toString(), "{" + control + "}", 400);
        cancelHttp(parentId, jobId.toString(), "{\"source\":\"KK\"}", 400);
        cancelHttp(
            parentId, jobId.toString(), "{\"source\":\"KK\",\"controlId\":\"invalid\"}", 400);
        cancelHttp(parentId, jobId.toString(), "{\"source\":\"KK\"," + control + "}", 204);
      } else {
        runtime.cancelJob(parentId, JobSource.KK, jobId.toString(), owner, identity.controlId());
      }
      if (!mode.equals("COMPLETED")) {
        assertTrue(threadState(job.childThreadId()).executionControl().isStopped());
        awaitTrue(
            () -> requireJoin(store, jobId).matched(), "physical cancellation freezes the receipt");
        assertEquals(ThreadJoinOutcome.CANCELLED, requireJoinReceipt(store, jobId).outcome());
      } else {
        assertEquals(ThreadJoinOutcome.COMPLETED, requireJoinReceipt(store, jobId).outcome());
      }
      assertEquals(ThreadExecutionControl.RUNNABLE, threadState(parentId).executionControl());
      long version = threadState(job.childThreadId()).version();
      Long head = headEntryId(job.childThreadId());
      runtime.cancelJob(parentId, JobSource.KK, jobId.toString(), owner, nextId());
      assertEquals(version, threadState(job.childThreadId()).version());
      assertEquals(head, headEntryId(job.childThreadId()));
      assertThrows(
          DomainException.class,
          () -> runtime.cancelJob(parentId, JobSource.KK, jobId.toString(), nextId(), nextId()));
      if (mode.equals("RUNNING")) {
        assertEquals(ThreadCommandState.QUEUED, resultCommands(parentId).getFirst().state());
        echoGateway.release("reply:" + rootPrompt);
      }
      echoGateway.release(heldPrompt);
      if (pair) {
        awaitTrue(
            () ->
                resultCommands(parentId).size() == 1
                    && resultCommands(parentId).getFirst().state() == ThreadCommandState.APPLIED,
            "cancelled receipt is materialized");
        assertEquals(
            ThreadRuntimeStatus.WAITING, runtime.getThreadSnapshot(parentId).runtimeStatus());
        assertEquals(calls, echoGateway.calls());
        echoGateway.release(secondPrompt);
      }
      awaitTrue(
          () -> runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
          "parent converges");
      assertEquals(pair ? 2 : 1, resultCommands(parentId).size());
      if (!pair && !mode.equals("COMPLETED")) {
        assertEquals(calls, echoGateway.calls());
      }
      awaitTrue(
          () -> {
            var parentState = threadState(parentId);
            return parentState.inputThroughSequence() == parentState.nextCommandSequence() - 1;
          },
          "the receipt is recorded before replay is compared");
      var parentBefore = threadState(parentId);
      runtime.cancelJob(parentId, JobSource.KK, jobId.toString(), owner, nextId());
      assertEquals(parentBefore, threadState(parentId));
      if (mode.equals("NESTED")) {
        Long leafId =
            jdbc.queryForObject(
                "select child_thread_id from harness_thread_join where parent_thread_id = ?",
                Long.class,
                job.childThreadId());
        assertTrue(threadState(leafId).executionControl().isStopped());
      }
      if (mode.equals("TOOL")) {
        awaitTrue(interruptedTool::get, "running tool receives cancellation after commit");
      }
      if (mode.equals("RESUME") || mode.equals("TOOL")) {
        runtime.submitTurn(
            new TurnCommand.Start(
                parentId,
                owner,
                UUID.randomUUID(),
                headEntryId(parentId),
                null,
                AgentMessage.user(
                    "ASYNC_RESUME|"
                        + worker.getName()
                        + "|"
                        + job.childThreadId()
                        + "|continued report"),
                identity.agent(),
                identity.placement(),
                identity.spaceId()),
            AcceptancePreflight.IDENTITY);
        awaitTrue(
            () ->
                resultCommands(parentId).size() == 2
                    && runtime.getThreadSnapshot(parentId).runtimeStatus()
                        == ThreadRuntimeStatus.IDLE,
            "stopped child resumes as a new Job");
        assertEquals(
            2,
            jdbc.queryForObject(
                "select count(*) from harness_thread_join where child_thread_id = ?",
                Integer.class,
                job.childThreadId()));
      }

    } finally {
      toolGate.countDown();
      echoGateway.release(heldPrompt);
      if (pair) {
        echoGateway.release(secondPrompt);
      }
      if (mode.equals("RUNNING")) {
        echoGateway.release("reply:" + rootPrompt);
      }
    }
  }

  private void cancelHttp(Long parent, String job, String body, int status) throws Exception {
    var uri =
        URI.create(
            "http://localhost:"
                + port
                + "/api/harness/threads/"
                + parent
                + "/jobs/"
                + job
                + "/cancel");
    var response =
        HttpClient.newHttpClient()
            .send(
                adminRequest(uri)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), response.body());
  }

  private AgentCreateDTO builtinAgent(String name, List<Long> subagentIds) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name + "-" + UUID.randomUUID());
    dto.setDriver("builtin");
    dto.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where name = 'acceptance-stub' and owner_user_id = ?",
            Long.class,
            frozenAgent.ownerId()));
    dto.setVariant("default");
    dto.setSubagentIds(subagentIds);
    return dto;
  }

  private AgentRuntime resolveAgent(Long agentId) {
    return new TransactionTemplate(transactionManager)
        .execute(status -> agentSnapshots.resolve(agentId, null));
  }

  private HarnessWorkDispatcher startTestDispatcher() {
    return startTestDispatcher(threadProcessor::process);
  }

  private HarnessWorkDispatcher startTestDispatcher(Consumer<ClaimedWork> threadHandler) {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 64);
    ExecutorService drainExecutor =
        Executors.newSingleThreadExecutor(daemonThreads("thread-join-test-drain-"));
    ExecutorService workerExecutor =
        new ThreadPoolExecutor(
            4,
            4,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            daemonThreads("thread-join-test-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService pollScheduler =
        Executors.newSingleThreadScheduledExecutor(daemonThreads("thread-join-test-poll-"));
    testExecutors.add(drainExecutor);
    testExecutors.add(workerExecutor);
    testExecutors.add(pollScheduler);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config,
            drainExecutor,
            workerExecutor,
            pollScheduler,
            Map.of(
                WorkTargetType.THREAD,
                threadHandler,
                BuiltinWorkType.MODEL,
                modelProcessor::process,
                WorkTargetType.TOOL,
                toolProcessor::process));
    testDispatchers.add(dispatcher);
    dispatcher.start();
    return dispatcher;
  }

  private static ThreadFactory daemonThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  private ThreadState threadState(Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }

  private Long headEntryId(Long threadId) {
    return threadState(threadId).headEntryId();
  }

  private List<ThreadCommand> commandsOf(Long threadId) {
    return store.transaction(tx -> loadCommandsByThread(tx, threadId));
  }

  private List<ThreadCommand> resultCommands(Long parentThreadId) {
    return commandsOf(parentThreadId).stream().filter(this::isJobResultNotification).toList();
  }

  private boolean isJobResultNotification(ThreadCommand command) {
    if (command.type() != ThreadCommandType.NOTIFICATION) {
      return false;
    }
    if (command.appliedEntryId() != null) {
      return store.transaction(
          tx ->
              tx.entries()
                  .find(command.appliedEntryId())
                  .map(
                      entry ->
                          entry.payload() instanceof NotificationPayload notification
                              && notification.kind() == NotificationKind.JOB_RESULT)
                  .orElse(false));
    }
    return command.payload() instanceof NotificationCommandPayload notification
        && notification.notification().kind() == NotificationKind.JOB_RESULT;
  }

  private static void awaitTrue(BooleanSupplier condition, String message) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while waiting for: " + message, interrupted);
      }
    }
    throw new AssertionError("timed out waiting for: " + message);
  }

  @AfterEach
  void stopTestDispatchers() throws InterruptedException {
    for (HarnessWorkDispatcher dispatcher : testDispatchers) {
      dispatcher.stop();
    }
    testDispatchers.clear();
    for (ExecutorService executor : testExecutors) {
      executor.shutdownNow();
    }
    for (ExecutorService executor : testExecutors) {
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("test executor did not terminate: " + executor);
      }
    }
    testExecutors.clear();
  }
}
