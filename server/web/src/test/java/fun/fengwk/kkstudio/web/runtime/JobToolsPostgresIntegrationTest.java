package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 单 Job 取消：真实 PostgreSQL、Runtime、Processor 与受控模型。 */
@Import(JobToolsPostgresIntegrationTest.Configuration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class JobToolsPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final long AWAIT_SECONDS = 60;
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

  @Test
  void modelListsTwoJobsCancelsOneAndResumesOnlyForTheOther() {
    Long owner = frozenAgent.ownerId();
    var worker = agents.createAgent(owner, builtinAgent("worker", List.of()));
    var parentConfig = builtinAgent("coordinator", List.of(worker.getId()));
    parentConfig.setTools(List.of("task"));
    var parent = agents.createAgent(owner, parentConfig);
    gateway.worker = worker.getName();
    echoGateway.hold("held-one");
    echoGateway.hold("held-two");
    when(hostQueries.ready(any()))
        .thenAnswer(call -> Optional.of(new HostStamp(call.getArgument(0), new UUID(0, 1))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    Long environment = nextId();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,registration_token_hash,config) values (?,?,'jobs-tool-test',repeat('a',64),'{}'::jsonb)",
        environment,
        owner);
    var space = chatSpaces.create(owner, "jobs tools");
    Long thread =
        sessionCreation
            .create(
                owner,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Jobs tools",
                    null,
                    environment,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    parent.getId(),
                    List.of(new HarnessUserMessageContentDTO.TextDTO("OWN_JOBS"))))
            .threadId();
    startTestDispatcher();
    try {
      awaitTrue(
          () ->
              gateway.stage.get() >= 4
                  && resultCommands(thread).size() == 1
                  && runtime.getThreadSnapshot(thread).runtimeStatus()
                      == ThreadRuntimeStatus.WAITING,
          "cancelled child must settle without resuming the parent");
      assertEquals(4, gateway.stage.get());
      assertEquals(2, gateway.listed.lines().count(), gateway.listed);
      assertTrue(gateway.listed.contains("held-one"), gateway.listed);
      assertTrue(gateway.listed.contains("held-two"), gateway.listed);
      echoGateway.release("held-two");
      awaitTrue(
          () ->
              gateway.stage.get() == 5
                  && runtime.getThreadSnapshot(thread).runtimeStatus() == ThreadRuntimeStatus.IDLE,
          "remaining child completion must resume parent");
      assertEquals(2, resultCommands(thread).size());
    } finally {
      echoGateway.release("held-one");
      echoGateway.release("held-two");
    }
  }

  @Autowired private JobsGateway gateway;

  static class Configuration {
    @Bean
    @Primary
    SkillRelay testSkillRelay() {
      return mock(SkillRelay.class);
    }

    @Bean
    @Primary
    EnvironmentHostQueries hosts() {
      return mock(EnvironmentHostQueries.class);
    }

    @Bean
    EchoModelGateway echo() {
      return new EchoModelGateway();
    }

    @Bean
    @Primary
    JobsGateway jobs(EchoModelGateway echo) {
      return new JobsGateway(echo);
    }
  }

  static class JobsGateway extends SingleModelGateway {
    final EchoModelGateway echo;
    final AtomicInteger stage = new AtomicInteger();
    String worker;
    volatile String listed = "";

    JobsGateway(EchoModelGateway echo) {
      this.echo = echo;
    }

    @Override
    public Admission admit(Execution execution) {
      String history = execution.request().messages().toString();
      if (!history.contains("OWN_JOBS")) {
        return echo.admit(execution);
      }
      int step = stage.getAndIncrement();
      List<ProviderToolCall> calls = new ArrayList<>();
      if (step == 0) {
        for (String prompt : List.of("held-one", "held-two")) {
          var input =
              HarnessJson.STRICT
                  .createObjectNode()
                  .put("title", prompt)
                  .put("subagent_type", worker)
                  .put("prompt", prompt);
          calls.add(new ProviderToolCall(prompt, "task", input.toString()));
        }
      } else if (step == 1) {
        calls.add(new ProviderToolCall("list", "job_list", "{}"));
      } else if (step == 2) {
        listed =
            execution.request().messages().stream()
                .flatMap(message -> message.contents().stream())
                .filter(ProviderToolResultBlock.class::isInstance)
                .map(ProviderToolResultBlock.class::cast)
                .filter(result -> result.toolName().equals("job_list"))
                .flatMap(result -> result.contents().stream())
                .filter(ProviderTextBlock.class::isInstance)
                .map(ProviderTextBlock.class::cast)
                .map(ProviderTextBlock::text)
                .collect(Collectors.joining("\n"));
        var matcher =
            Pattern.compile("(?m)^([1-9][0-9]*) \\| SUBAGENT \\| held-one \\|").matcher(listed);
        assertTrue(matcher.find(), listed);
        calls.add(
            new ProviderToolCall(
                "cancel", "job_cancel", "{\"ids\":[\"" + matcher.group(1) + "\"]}"));
      }
      var response =
          new ProviderResponse(
              calls.isEmpty() ? "phase done" : null,
              null,
              calls,
              GenerationStopReason.COMPLETE,
              new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
              null,
              null);
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          return new Succeeded(new ProviderCompletion(response));
        }

        @Override
        public void close() {}
      };
    }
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

  private List<ThreadCommand> commandsOf(Long threadId) {
    return store.transaction(tx -> loadCommandsByThread(tx, threadId));
  }

  private List<ThreadCommand> resultCommands(Long parentThreadId) {
    return commandsOf(parentThreadId).stream()
        .filter(
            command ->
                command.type() == ThreadCommandType.NOTIFICATION
                    && isJobResultNotification(command))
        .toList();
  }

  private boolean isJobResultNotification(ThreadCommand command) {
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
