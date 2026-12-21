package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionBranchContract;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.ForkPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.model.ModelRequestMaterializer;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelStreamConfig;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionBranchPrompts;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionPrompts;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 真实临时 PostgreSQL 端到端集成测试：覆盖压缩子 Thread 创建、父 durable wait、子真实执行到终态、父消费并按摘要提交。 */
class PostgresqlCompactionChildTest {

  private static final ModelUsage OVER_THRESHOLD_USAGE =
      new ModelUsage(90_000L, 2L, 0L, 0L, Map.of(), 0L, 90_002L);
  private static final int CONTEXT_WINDOW = 100_000;
  private static final int MAX_OUTPUT_TOKENS = 16_384;

  private static final InvocationRetryPolicy NO_RETRY =
      new InvocationRetryPolicy(
          0, InvocationRetryBackoffStrategy.FIXED, Duration.ofSeconds(5), Duration.ofSeconds(5));
  private static final InvocationRetryPolicy RETRY_ONCE =
      new InvocationRetryPolicy(
          1, InvocationRetryBackoffStrategy.FIXED, Duration.ofMillis(1), Duration.ofMillis(1));

  private HarnessStore store;
  private HarnessRuntime runtime;
  private ThreadProcessor processor;
  private ScheduledExecutorService scheduler;
  private ScriptedChildGateway gateway;
  private ModelProcessor modelProcessor;
  private TurnResolver resolver;
  private volatile InvocationRetryPolicy retryPolicy = NO_RETRY;

  /** 在已 spawn 的 owner 上补两段越过压缩阈值的闭合历史，并把 spawn 源命令标记为第一段的实际输入。 */
  private void seedOwnerCompactionHistory(UUID ownerThreadId) {
    store.transaction(
        tx -> {
          ThreadState owner = ThreadLifecycleCoordinator.lockThreadWithParent(tx, ownerThreadId);
          BranchSettings settings = tx.entries().loadPath(owner.headEntryId()).baseSettings();
          ThreadCommand source =
              tx.commands().listQueued(ownerThreadId).stream()
                  .filter(command -> command.sequence() == 1L)
                  .findFirst()
                  .orElseThrow();
          UserMessageCommandPayload sourcePayload = (UserMessageCommandPayload) source.payload();
          TurnIdentity identity = Objects.requireNonNull(sourcePayload.identity());
          UUID turn1StartId = tx.nextId();
          UUID turn1UserId = tx.nextId();
          UUID turn1AssistantId = tx.nextId();
          UUID turn1EndId = tx.nextId();
          UUID turn2StartId = tx.nextId();
          UUID turn2UserId = tx.nextId();
          UUID turn2AssistantId = tx.nextId();
          UUID turn2EndId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      turn1StartId,
                      owner.sessionId(),
                      owner.headEntryId(),
                      inputTurnStart(settings, ownerThreadId, identity),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn1UserId,
                      owner.sessionId(),
                      turn1StartId,
                      new MessagePayload(sourcePayload.message(), null, null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn1AssistantId,
                      owner.sessionId(),
                      turn1UserId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new TextMessageContent(
                                      "historical assistant " + "a".repeat(50_000)))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn1EndId,
                      owner.sessionId(),
                      turn1AssistantId,
                      new TurnEndPayload(turn1StartId, TurnEndOutcome.COMPLETED, false, null, null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2StartId,
                      owner.sessionId(),
                      turn1EndId,
                      inputTurnStart(settings, ownerThreadId, identity),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2UserId,
                      owner.sessionId(),
                      turn2StartId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.USER,
                              List.of(
                                  new TextMessageContent(
                                      "user asks a very long question" + "x".repeat(90_000)))),
                          null,
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2AssistantId,
                      owner.sessionId(),
                      turn2UserId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new TextMessageContent("historical reply"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE, OVER_THRESHOLD_USAGE),
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2EndId,
                      owner.sessionId(),
                      turn2AssistantId,
                      new TurnEndPayload(turn2StartId, TurnEndOutcome.COMPLETED, false, null, null),
                      T1));
          ThreadCommand appliedSource =
              tx.commands().loadQueued(ownerThreadId).stream()
                  .filter(command -> command.sequence() == 1L)
                  .findFirst()
                  .orElseThrow();
          tx.commands().update(List.of(appliedSource.markApplied(turn1StartId)));
          tx.threads().update(owner.advanceHeadAndInputThroughSequence(turn2EndId, 1L, T1));
          return null;
        });
  }

  private static TurnStartPayload inputTurnStart(
      BranchSettings settings, UUID ownerThreadId, TurnIdentity identity) {
    return new TurnStartPayload(
        TurnStartReason.INPUT,
        settings,
        ownerThreadId,
        CONTEXT_WINDOW,
        MAX_OUTPUT_TOKENS,
        null,
        null,
        null,
        identity);
  }

  /** 测试只需 Stop 的真实 Model 取消语义，不执行任何工具。 */
  private ToolProcessor noOpToolProcessor() {
    ToolGateway gateway =
        new ToolGateway() {
          @Override
          public ToolGateway.PreflightResult preflight(
              ToolInvocationRequest request, ExecutionScope scope) {
            throw new UnsupportedOperationException("no tools in this test");
          }

          @Override
          public ToolGateway.Admission admit(ToolGateway.Execution execution) {
            throw new UnsupportedOperationException("no tools in this test");
          }

          @Override
          public ToolGateway.Run reattach(ToolGateway.ReattachExecution execution) {
            throw new UnsupportedOperationException("no tools in this test");
          }
        };
    return new ToolProcessor(
        store,
        gateway,
        event -> {},
        new ToolProcessorConfig(
            () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(5)),
            () -> NO_RETRY,
            () -> Duration.ofSeconds(5),
            () -> Duration.ofSeconds(5),
            Duration.ofMinutes(10)),
        Clock.fixed(T1, ZoneOffset.UTC),
        scheduler,
        Runnable::run,
        ExecutionExitTestSupport.lifecycle(store, Clock.fixed(T1, ZoneOffset.UTC)),
        ExecutionExitTestSupport.confirmer(store, Clock.fixed(T1, ZoneOffset.UTC)),
        (sessionId, toolName, result) -> result);
  }

  /** 处理 THREAD Work 直到目标 owner 被处理；Stop 提前投递的父通知 Work 一并 drain，避免污染目标断言。 */
  private CompactThreadCommand.Idle manualCommand(UUID threadId) {
    ThreadState thread = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    TurnIdentity identity =
        store.transaction(tx -> tx.entries().loadPath(thread.headEntryId())).entries().stream()
            .filter(entry -> entry.payload() instanceof TurnStartPayload)
            .map(entry -> (TurnStartPayload) entry.payload())
            .filter(start -> start.ownerThreadId().equals(threadId))
            .map(TurnStartPayload::identity)
            .filter(Objects::nonNull)
            .reduce((first, next) -> next)
            .orElseThrow();
    return new CompactThreadCommand.Idle(
        threadId,
        identity.actorId(),
        thread.headEntryId(),
        identity.agent(),
        identity.placement(),
        identity.authorizationSource());
  }

  private boolean processThreadWorkUntil(UUID expectedThreadId) {
    for (int i = 0; i < 8; i++) {
      Optional<ClaimedWork> claim = claimNextThreadWork();
      if (claim.isEmpty()) {
        return false;
      }
      if (processor.process(claim.get()) != ThreadProcessResult.COMPLETED) {
        return false;
      }
      if (expectedThreadId.equals(claim.get().target().id())) {
        return true;
      }
    }
    return false;
  }

  private Optional<ClaimedWork> claimNextThreadWork() {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null));
  }

  private List<ExecutionExitFact> loadUnconfirmedExecutions(UUID threadId) {
    return store.transaction(tx -> tx.exits().loadUnconfirmed(threadId));
  }

  private int countIncompleteChildJoins(UUID parentThreadId) {
    return store.transaction(tx -> tx.joins().countIncompleteChildren(parentThreadId));
  }

  private long version(UUID threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow().version());
  }

  /** 外层父 Thread 上按 notificationId 去重的通知数量（含已物化与仍为命令的交付）。 */
  private int notificationCount(UUID parentThreadId) {
    return store.transaction(
        tx -> {
          Set<UUID> notificationIds = new HashSet<>();
          for (ThreadCommand command : loadCommandsByThread(tx, parentThreadId)) {
            if (command.type().isNotification()) {
              notificationIds.add(
                  ((NotificationCommandPayload) command.payload()).notificationId());
            }
          }
          EntryPath path =
              tx.entries().loadPath(tx.threads().find(parentThreadId).orElseThrow().headEntryId());
          for (Entry entry : path.entries()) {
            if (entry.payload() instanceof NotificationPayload notification) {
              notificationIds.add(notification.notificationId());
            }
          }
          return notificationIds.size();
        });
  }

  /** release 后独立 join、关闭 processor 与 scheduler；所有清理失败均返回给调用方保留。 */
  private List<Throwable> cleanup(
      HoldingModelGateway holdingGateway,
      ModelProcessor stoppingModelProcessor,
      ToolProcessor toolProcessor,
      ExecutorService executionExecutor,
      Thread executionThread) {
    List<Throwable> failures = new ArrayList<>();
    holdingGateway.release();
    if (executionThread != null) {
      try {
        if (!executionThread.join(Duration.ofSeconds(5))) {
          failures.add(new AssertionError("model execution thread must exit after release"));
        }
      } catch (Throwable failure) {
        failures.add(failure);
      }
    }
    if (stoppingModelProcessor != null) {
      try {
        stoppingModelProcessor.close();
      } catch (Throwable failure) {
        failures.add(failure);
      }
    }
    if (toolProcessor != null) {
      try {
        toolProcessor.close();
      } catch (Throwable failure) {
        failures.add(failure);
      }
    }
    if (executionExecutor != null) {
      try {
        executionExecutor.shutdownNow();
        if (!executionExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
          failures.add(new AssertionError("model execution executor must terminate"));
        }
      } catch (Throwable failure) {
        failures.add(failure);
      }
    }
    try {
      scheduler.shutdownNow();
      if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
        failures.add(new AssertionError("scheduler must terminate"));
      }
    } catch (Throwable failure) {
      failures.add(failure);
    }
    return failures;
  }

  /** 普通 Turn 解析出的输出预算与 cache 覆盖：仅在本测试内模拟“当前配置给压缩子的预算/缓存档位”。 */
  private Integer resolvedOutputTokens;

  private ProviderCacheControl resolvedCacheControl;

  /** 记录每次普通 Turn 解析出的 spec：用于在断言收紧结果的同时证明“收紧前确实更大 / 带 cache”。 */
  private final List<ModelRequestSpec> observedResolvedSpecs = new CopyOnWriteArrayList<>();

  /** 模拟平台请求前预算判定：本测试类的基线历史第一次请求必须先压缩。 */
  private final AtomicBoolean compactionRequired = new AtomicBoolean(true);

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    Clock clock = Clock.fixed(T1, ZoneOffset.UTC);
    scheduler = Executors.newSingleThreadScheduledExecutor();
    resolver =
        (threadId, rootSessionId, path, preparation) -> {
          if (preparation != null) {
            ModelSelection compactorModel = ModelSelection.model("compactor-model", "v1");
            return new TurnResolver.CompactionResolved(
                BuiltinExecution.of(compactorModel),
                4096L,
                CONTEXT_WINDOW,
                MAX_OUTPUT_TOKENS,
                new BranchSettings("compaction", BuiltinExecution.of(compactorModel)));
          }
          if (compactionRequired.compareAndSet(true, false)) {
            return new TurnResolver.CompactionRequired(CONTEXT_WINDOW);
          }
          ModelRequestSpec spec = resolvedSpec(path.baseSettings());
          observedResolvedSpecs.add(spec);
          return new TurnResolver.Resolved(
              spec,
              CONTEXT_WINDOW,
              resolvedOutputTokens != null ? resolvedOutputTokens : MAX_OUTPUT_TOKENS);
        };
    runtime =
        new HarnessRuntime(
            store, builtinRegistry(store, resolver), () -> new CompactionConfig(20_000));
    processor =
        new ThreadProcessor(
            store,
            builtinRegistry(store, resolver),
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000)));
    gateway = new ScriptedChildGateway();
    modelProcessor =
        new ModelProcessor(
            store,
            gateway,
            event -> {},
            new ModelProcessorConfig(
                () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(5)),
                () -> retryPolicy,
                () -> Duration.ofSeconds(5),
                ModelStreamConfig.DEFAULT,
                null,
                providerName -> ModelHttpErrorPolicy.DEFAULT),
            clock,
            scheduler,
            Runnable::run,
            Runnable::run,
            ExecutionExitTestSupport.lifecycle(store, clock));
  }

  @AfterEach
  void tearDown() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  @Test
  void compactionChildLifecycleEndToEnd() {
    // a. seed 一个父 Session/ROOT + 历史，使自动压缩在 threshold 下被规划
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    assertTrue(findModelInvocationByTurn(parentId, baseline.turnStartEntryId()).isEmpty());

    UUID userCommandId = seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);

    // b. claim 父线程直到规划出压缩
    processNext(parentId);

    EntryPath parentPath1 = path(parentId);
    assertEquals(10, parentPath1.entries().size());
    Entry compactionStartEntry = parentPath1.head();
    assertInstanceOf(TurnStartPayload.class, compactionStartEntry.payload());
    TurnStartPayload startPayload = (TurnStartPayload) compactionStartEntry.payload();
    assertEquals(TurnStartReason.COMPACTION, startPayload.reason());
    assertEquals(parentId, startPayload.ownerThreadId());

    // 父 TURN_START.compaction 的 run group 完整
    CompactionStart compaction = startPayload.compaction();
    assertNotNull(compaction);
    assertNotNull(compaction.execution());
    assertEquals(
        BuiltinExecution.of(ModelSelection.model("compactor-model", "v1")), compaction.execution());
    assertNotNull(compaction.outputBudget());
    assertTrue(compaction.outputBudget() > 0);
    assertNotNull(compaction.childThreadId());
    assertNotNull(compaction.joinInvocationId());
    assertEquals(CompactionTrigger.THRESHOLD, compaction.trigger());

    UUID childThreadId = compaction.childThreadId();
    UUID joinInvocationId = compaction.joinInvocationId();

    // 父线程没有 ModelInvocation
    assertTrue(findModelInvocationByTurn(parentId, compactionStartEntry.id()).isEmpty());

    // 子 Thread 复用主 Session 与共享切点前缀，只追加 FORK / SETTINGS，不创建 ROOT 或复制 Entry。
    store.transaction(
        tx -> {
          ThreadState parentThread = tx.threads().lock(parentId).orElseThrow();
          ThreadState childThread = tx.threads().lock(childThreadId).orElseThrow();
          assertEquals(parentId, childThread.parentThreadId());
          assertEquals(parentThread.sessionId(), childThread.sessionId());
          assertEquals(parentThread.rootThreadId(), childThread.rootThreadId());
          Session childSession = tx.sessions().find(childThread.sessionId()).orElseThrow();
          assertNotNull(childSession);
          EntryPath childPath = tx.entries().loadPath(childThread.headEntryId());
          EntryPath ownerPath = tx.entries().loadPath(parentThread.headEntryId());
          int cutIndex =
              ownerPath.entries().stream().map(Entry::id).toList().indexOf(compaction.cutEntryId());
          assertTrue(cutIndex >= 0);
          assertEquals(
              ownerPath.entries().subList(0, cutIndex + 1),
              childPath.entries().subList(0, cutIndex + 1));
          assertInstanceOf(ForkPayload.class, childPath.entries().get(cutIndex + 1).payload());
          ForkPayload fork = (ForkPayload) childPath.entries().get(cutIndex + 1).payload();
          assertEquals(compaction.cutEntryId(), fork.sourceEntryId());
          assertEquals(
              childThreadId, ((SettingsPayload) childPath.head().payload()).ownerThreadId());

          // 子第一条 command 的 payload 是 CustomMessageCommandPayload（摘要 instruction，非空）
          List<ThreadCommand> childCommands = loadCommandsByThread(tx, childThreadId);
          assertEquals(1, childCommands.size());
          ThreadCommand childFirstCmd = childCommands.getFirst();
          assertEquals(1L, childFirstCmd.sequence());
          assertEquals(ThreadCommandType.CUSTOM_MESSAGE, childFirstCmd.type());
          assertInstanceOf(CustomMessageCommandPayload.class, childFirstCmd.payload());
          CustomMessageCommandPayload promptPayload =
              (CustomMessageCommandPayload) childFirstCmd.payload();
          TextMessageContent textContent =
              (TextMessageContent) promptPayload.message().contents().getFirst();
          assertFalse(textContent.text().isBlank());

          // 存在 delivery == SETTLE_OWNER_TURN、childThreadId = 子、未 matched 的 join
          ThreadJoin join = tx.joins().find(joinInvocationId).orElseThrow();
          assertEquals(JoinDelivery.SETTLE_OWNER_TURN, join.delivery());
          // 压缩子的创建来源与约束经 PostgreSQL 持久化后原样读回。
          assertEquals(ThreadKind.COMPACTION, childThread.kind());
          assertEquals(false, childThread.constraints().allowAutoCompaction());
          assertEquals(
              compaction.outputBudget().intValue(), childThread.constraints().maxOutputTokens());
          assertEquals(parentId, join.parentThreadId());
          assertEquals(childThreadId, join.childThreadId());
          assertFalse(join.matched());
          assertNull(join.terminalEntryId());
          assertNull(join.finalAnswerEntryId());
          return null;
        });

    // 子 THREAD Work 被请求
    assertTrue(hasWork(WorkTargetType.THREAD, childThreadId));

    // c. 父 durable wait：父没有待处理 Work（除子之外没有父自身的 THREAD/MODEL Work）、父历史没有新的 TURN_END
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));
    assertEquals(compactionStartEntry.id(), path(parentId).head().id());
    assertFalse(path(parentId).head().payload() instanceof TurnEndPayload);

    // 用户原始输入仍然在父队列中未被消费
    List<ThreadCommand> parentQueued =
        store.transaction(
            tx -> {
              tx.threads().lock(parentId);
              return tx.commands().loadQueued(parentId);
            });
    assertEquals(1, parentQueued.size());
    assertEquals(userCommandId, parentQueued.getFirst().idempotencyKey());

    // d. 真实执行子 Thread：claim 子线程（注入的 TurnResolver 对子返回普通 Resolved）
    processNext(childThreadId);

    // 子线程产生了 ModelInvocation，状态为 READY
    ModelInvocation childModel =
        store.transaction(
            tx -> {
              ThreadState childThread = tx.threads().lock(childThreadId).orElseThrow();
              UUID childTurn =
                  tx.entries()
                      .loadPath(childThread.headEntryId())
                      .openTurnStart()
                      .orElseThrow()
                      .id();
              return builtin(store, tx)
                  .findModelInvocationByTurn(childThreadId, childTurn)
                  .orElseThrow();
            });
    assertEquals(ModelInvocationStatus.READY, childModel.status());

    // 把它的 ModelInvocation 推进到 SUCCEEDED
    String childSummaryText = "compacted summary of history";
    finishModel(childThreadId, childSummaryText);

    // 使子 turn 走完并结算
    processNext(childThreadId);

    // 断言 COMPACTION join 已 matched（terminalEntryId/finalAnswerEntryId 非空）
    ThreadJoin settledJoin = findJoin(joinInvocationId);
    assertTrue(settledJoin.matched());
    assertNotNull(settledJoin.terminalEntryId());
    assertNotNull(settledJoin.finalAnswerEntryId());

    EntryPath compactionPath = path(childThreadId);
    UUID rejectedBranchId = UUID.randomUUID();
    assertThrows(
        DomainException.class,
        () ->
            runtime.createExecutionBranch(
                childThreadId,
                null,
                compactionPath.head().id(),
                rejectedBranchId,
                "invalid compaction fork",
                openingForInvalidBranch(),
                AcceptancePreflight.IDENTITY));
    assertTrue(store.transaction(tx -> tx.threads().find(rejectedBranchId)).isEmpty());

    // 父 THREAD Work 被重新请求
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));

    // e. 父恢复并消费：claim 父线程
    processNext(parentId);

    // 断言父历史新增 CompactionPayload（summaryText 等于子最终 assistant 文本）+ TurnEndPayload(COMPLETED)
    EntryPath parentPathFinal = path(parentId);
    assertEquals(12, parentPathFinal.entries().size());
    Entry compactionResultEntry = parentPathFinal.entries().get(10);
    assertInstanceOf(CompactionPayload.class, compactionResultEntry.payload());
    CompactionPayload compactionPayload = (CompactionPayload) compactionResultEntry.payload();
    assertEquals(childSummaryText, compactionPayload.summaryText());
    assertNotNull(compactionPayload.assistantMetadata());
    assertEquals(GenerationStopReason.COMPLETE, compactionPayload.assistantMetadata().stopReason());
    assertEquals(
        new ModelUsage(100L, 20L, 0L, 0L, Map.of(), 0L, 120L),
        compactionPayload.assistantMetadata().usage());

    Entry turnEndEntry = parentPathFinal.entries().get(11);
    assertEquals(parentPathFinal.head().id(), turnEndEntry.id());
    assertInstanceOf(TurnEndPayload.class, turnEndEntry.payload());
    TurnEndPayload endPayload = (TurnEndPayload) turnEndEntry.payload();
    assertEquals(compactionStartEntry.id(), endPayload.turnStartEntryId());
    assertEquals(TurnEndOutcome.COMPLETED, endPayload.outcome());
    assertTrue(endPayload.continueModel());

    // 父 head 推进
    ThreadState finalParentThread =
        store.transaction(tx -> tx.threads().find(parentId).orElseThrow());
    assertEquals(turnEndEntry.id(), finalParentThread.headEntryId());

    // 父无 ModelInvocation
    assertTrue(findModelInvocationByTurn(parentId, compactionStartEntry.id()).isEmpty());

    // f. 下一次请求：新 SYSTEM 基线 + 摘要 wrapper + 保留尾部，切点前历史不再回放。
    processNext(parentId);
    EntryPath requestPath = path(parentId);
    UUID retryTurnId = requestPath.openTurnStart().orElseThrow().id();
    ModelInvocation retryInvocation =
        store.transaction(
            tx ->
                builtin(store, tx).findModelInvocationByTurn(parentId, retryTurnId).orElseThrow());
    ProviderRequest request =
        new ModelRequestMaterializer().materialize(requestPath, retryInvocation.requestSpec());
    List<String> requestTexts =
        request.messages().stream().map(PostgresqlCompactionChildTest::messageText).toList();
    assertEquals(CompactionPrompts.compactedContext(childSummaryText), requestTexts.getFirst());
    assertTrue(
        requestTexts.stream().anyMatch(text -> text.contains("user asks a very long question")));
    assertFalse(requestTexts.stream().anyMatch(text -> text.contains("historical user ")));
    assertFalse(requestTexts.stream().anyMatch(text -> text.contains("historical assistant ")));

    int lastBaselineIndex = -1;
    int lastCompactionIndex = -1;
    for (int i = 0; i < requestPath.entries().size(); i++) {
      EntryPayload payload = requestPath.entries().get(i).payload();
      if (payload instanceof SystemPayload system && system.baseline()) {
        lastBaselineIndex = i;
      } else if (payload instanceof CompactionPayload) {
        lastCompactionIndex = i;
      }
    }
    assertTrue(lastBaselineIndex > lastCompactionIndex);
  }

  private static String messageText(ProviderMessage message) {
    StringBuilder text = new StringBuilder();
    for (ProviderContentBlock block : message.contents()) {
      if (block instanceof ProviderTextBlock textBlock) {
        text.append(textBlock.text());
      }
    }
    return text.toString();
  }

  /**
   * 子压缩调用真实经 ModelProcessor 收到不可重试的 OVERFLOW：子执行失败、父压缩 turn FAILED、不递归创建压缩子、不留残留 Work，
   * 且原历史上下文不变。压缩子身份只由 durable COMPACTION Join 事实决定。
   */
  @Test
  void directlyStoppingCompactionBranchStopsOwnerTurnUntilNextUserInput() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    TurnStartPayload start = (TurnStartPayload) path(parentId).head().payload();
    UUID branchId = start.compaction().childThreadId();
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime, new StopCommand(branchId, UUID.randomUUID(), version(branchId))));
    processNext(parentId);

    EntryPath stoppedPath = path(parentId);
    assertInstanceOf(TurnEndPayload.class, stoppedPath.head().payload());
    TurnEndPayload end = (TurnEndPayload) stoppedPath.head().payload();
    assertEquals(TurnEndOutcome.STOPPED, end.outcome());
    assertEquals(TurnEndReason.USER_STOP, end.reason());
    assertFalse(end.continueModel());
    Entry result = stoppedPath.entries().get(stoppedPath.entries().size() - 2);
    assertInstanceOf(AssistantErrorPayload.class, result.payload());
    assertEquals("CANCELLED", ((AssistantErrorPayload) result.payload()).error().code());
    assertFalse(snapshot(parentId).thread().executionControl().isStopped());
    assertEquals(1, queuedCommandCount(parentId));
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));
  }

  /** Session 深删闭包同时删除同 Session 的 COMPACTION 分支，不残留 Thread 或 Entry。 */
  @Test
  void sessionDeletionRemovesTheCompactionBranch() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    EntryPath parentPath = path(parentId);
    TurnStartPayload start = assertInstanceOf(TurnStartPayload.class, parentPath.head().payload());
    UUID childThreadId = start.compaction().childThreadId();

    // Session deletion requires every execution root and compaction child to be quiescent.
    processNext(childThreadId);
    finishModel(childThreadId, "compacted summary");
    processNext(childThreadId);
    processNext(parentId);
    processNext(parentId);
    finishModel(parentId, "final answer");
    processNext(parentId);

    runtime.deleteSessions(List.of(baseline.sessionId()), ids -> {}, ids -> {});

    assertTrue(store.transaction(tx -> tx.threads().find(parentId)).isEmpty());
    assertTrue(store.transaction(tx -> tx.threads().find(childThreadId)).isEmpty());
    assertTrue(store.transaction(tx -> tx.sessions().find(baseline.sessionId())).isEmpty());
    assertNull(store.transaction(tx -> tx.entries().find(baseline.rootEntryId()).orElse(null)));
    assertNull(store.transaction(tx -> tx.entries().find(parentPath.head().id()).orElse(null)));
  }

  /** compact 工具的成功回执在 PostgreSQL 上排队 MANUAL 压缩：批次结束后的安全边界才创建分支。 */
  @Test
  void compactToolResultQueuesManualCompaction() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    compactionRequired.set(false);
    seedCompactToolTurn(parentId, baseline);
    requestThreadWork(parentId);

    processNext(parentId);

    EntryPath path = path(parentId);
    TurnStartPayload start = assertInstanceOf(TurnStartPayload.class, path.head().payload());
    assertEquals(TurnStartReason.COMPACTION, start.reason());
    assertEquals(CompactionTrigger.MANUAL, start.compaction().trigger());
    UUID childThreadId = start.compaction().childThreadId();
    store.transaction(
        tx -> {
          ThreadState parent = tx.threads().lock(parentId).orElseThrow();
          ThreadState child = tx.threads().lock(childThreadId).orElseThrow();
          assertEquals(parent.sessionId(), child.sessionId());
          assertEquals(parentId, child.parentThreadId());
          return null;
        });
  }

  /** 存储生命周期检查：可信内部命令夹具在 PostgreSQL 上原子提交 USER_REQUEST turn 与同 Session 分支，不覆盖生产 admission。 */
  @Test
  void manualCompactionCreatesSameSessionBranch() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    CompactThreadResult result = runtime.compactThread(manualCommand(parentId));

    EntryPath path = path(parentId);
    TurnStartPayload start = assertInstanceOf(TurnStartPayload.class, path.head().payload());
    assertEquals(TurnStartReason.COMPACTION, start.reason());
    assertEquals(CompactionTrigger.USER_REQUEST, start.compaction().trigger());
    assertEquals(result.childThreadId(), start.compaction().childThreadId());
    assertEquals(
        baseline.sessionId(),
        store.transaction(
            tx -> tx.threads().find(result.childThreadId()).orElseThrow().sessionId()));
  }

  /** 存储/生命周期夹具检查：脚本化 resolver 与 gateway 覆盖提交和后续消费，不作为生产手动压缩链验收。 */
  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "true, true"})
  void userRequestCompactionMaintainsSummary(boolean stopped, boolean updateSettings) {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    ThreadExecutionControl expectedControl =
        stopped ? ThreadExecutionControl.STOPPED : ThreadExecutionControl.RUNNABLE;
    long compactVersion = version(parentId);
    if (stopped) {
      StopResult stop =
          runtime.stopTurn(
              TurnControlCommands.stop(
                  runtime, new StopCommand(parentId, UUID.randomUUID(), compactVersion)));
      assertFalse(stop.replayed());
      assertEquals(expectedControl, stop.thread().executionControl());
      assertTrue(
          runtime.manualCompactionAvailability(manualCommand(parentId)).available(),
          "已确认退出的 STOPPED 只放行这类显式摘要维护");
      compactVersion = stop.thread().version();
    }

    CompactThreadResult result = runtime.compactThread(manualCommand(parentId));

    Entry plannedHead = path(parentId).head();
    TurnStartPayload start = assertInstanceOf(TurnStartPayload.class, plannedHead.payload());
    UUID turnStartEntryId = plannedHead.id();
    UUID childThreadId = result.childThreadId();
    UUID joinInvocationId = start.compaction().joinInvocationId();
    assertEquals(TurnStartReason.COMPACTION, start.reason());
    assertEquals(CompactionTrigger.USER_REQUEST, start.compaction().trigger());
    assertEquals(turnStartEntryId, result.turnStartEntryId());
    assertNotNull(childThreadId);
    assertEquals(JoinDelivery.SETTLE_OWNER_TURN, findJoin(joinInvocationId).delivery());
    assertFalse(findJoin(joinInvocationId).matched());

    // 父只挂一张等待摘要的票据：没有父 Work、没有父模型调用，执行控制也不因维护改变。
    assertEquals(expectedControl, snapshot(parentId).thread().executionControl());
    assertEquals(ThreadRuntimeStatus.RUNNING, snapshot(parentId).runtimeStatus());
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));
    assertTrue(findModelInvocationByTurn(parentId, turnStartEntryId).isEmpty());

    // 压缩子经真实 ModelProcessor 生成摘要：结算期间只有子执行被准入。
    compactionRequired.set(false);
    processNext(childThreadId);
    UUID childModelId = openChildModel(childThreadId);
    String summary = "maintenance summary";
    if (updateSettings) {
      // 设置 Work 若在摘要结算前到达，不能吞掉设置，也不能提前打开父模型回合。
      ThreadState parent = snapshot(parentId).thread();
      runtime.acceptCommands(
          new AcceptCommandsCommand(
              new AcceptCommandsTarget.Thread(
                  parentId, parent.headEntryId(), parent.nextCommandSequence()),
              List.of(
                  new NewThreadCommand(
                      new SetExecutionCommandPayload(branchSettings().execution()),
                      UUID.randomUUID()))),
          AcceptancePreflight.IDENTITY);
      processNext(parentId);
      assertEquals(1, queuedCommandCount(parentId));
    }
    runModelSuccess(childModelId, summary);
    processNext(childThreadId);
    assertTrue(findJoin(joinInvocationId).matched());
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));
    processNext(parentId);

    EntryPath settledPath = path(parentId);
    TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, settledPath.head().payload());
    assertEquals(turnStartEntryId, end.turnStartEntryId());
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertFalse(end.continueModel(), "USER_REQUEST maintenance never continues the owner model");
    Entry summaryEntry = settledPath.entries().get(settledPath.entries().size() - 2);
    CompactionPayload summaryPayload =
        assertInstanceOf(CompactionPayload.class, summaryEntry.payload());
    assertEquals(summary, summaryPayload.summaryText());

    if (updateSettings) {
      processNext(parentId);
    }
    // 维护成功不续作：父回到静止，不再请求 Work，也没有第二次模型准入。
    ThreadSnapshot settledSnapshot = snapshot(parentId);
    assertEquals(ThreadRuntimeStatus.IDLE, settledSnapshot.runtimeStatus());
    assertEquals(expectedControl, settledSnapshot.thread().executionControl());
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));
    assertEquals(0, queuedCommandCount(parentId));
    assertEquals(List.of(childModelId), gateway.admittedInvocationIds());

    // 下一次真实输入经真实 ModelProcessor 发往 Provider：请求首条已是新摘要。
    acceptUserMessage(parentId, "next request");
    assertEquals(ThreadExecutionControl.RUNNABLE, snapshot(parentId).thread().executionControl());
    processNext(parentId);
    UUID inputTurnId = path(parentId).openTurnStart().orElseThrow().id();
    UUID inputModelId = findModelInvocationByTurn(parentId, inputTurnId).orElseThrow().id();
    runModelSuccess(inputModelId, "answer to next request");
    ProviderRequest request = gateway.lastRequest();
    List<String> requestTexts =
        request.messages().stream().map(PostgresqlCompactionChildTest::messageText).toList();
    assertEquals(CompactionPrompts.compactedContext(summary), requestTexts.getFirst());
    assertTrue(requestTexts.stream().anyMatch(text -> text.contains("next request")));
    assertFalse(requestTexts.stream().anyMatch(text -> text.contains("historical user ")));
    assertFalse(requestTexts.stream().anyMatch(text -> text.contains("historical assistant ")));
  }

  /** 既有 compact 工具触发的 MANUAL 压缩仍以 COMPLETED + continueModel=true 结算，父模型以一条 CONTINUATION 回合续作。 */
  @Test
  void compactToolManualCompactionStillContinuesOwnerModel() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    compactionRequired.set(false);
    seedCompactToolTurn(parentId, baseline);
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    TurnStartPayload start = (TurnStartPayload) path(parentId).head().payload();
    assertEquals(CompactionTrigger.MANUAL, start.compaction().trigger());

    processNext(child.childThreadId());
    UUID childModelId = openChildModel(child.childThreadId());
    runModelSuccess(childModelId, "manual compaction summary");
    processNext(child.childThreadId());
    assertEquals(List.of(childModelId), gateway.admittedInvocationIds());
    processNext(parentId);

    EntryPath settledPath = path(parentId);
    TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, settledPath.head().payload());
    assertEquals(child.turnStartEntryId(), end.turnStartEntryId());
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertTrue(end.continueModel(), "model-triggered MANUAL compaction continues the owner");

    // 续作义务由父模型兑现：下一条回合是 CONTINUATION，且已规划出待执行的模型调用。
    processNext(parentId);
    EntryPath continuationPath = path(parentId);
    TurnStartPayload continuation =
        assertInstanceOf(TurnStartPayload.class, continuationPath.head().payload());
    assertEquals(TurnStartReason.CONTINUATION, continuation.reason());
    ModelInvocation continuationModel =
        findModelInvocationByTurn(parentId, continuationPath.head().id()).orElseThrow();
    assertEquals(ModelInvocationStatus.READY, continuationModel.status());
  }

  /** 普通请求因上下文溢出失败后只规划一次 OVERFLOW 压缩；重试再次溢出时直接失败，绝不递归压缩。 */
  @Test
  void overflowFailureCompactsOnceAndRejectsTheSecondOverflowRetry() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    compactionRequired.set(false);
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    UUID inputTurnId = path(parentId).openTurnStart().orElseThrow().id();
    UUID parentModelId = findModelInvocationByTurn(parentId, inputTurnId).orElseThrow().id();
    gateway.queue(
        new ModelGateway.Failed(
            new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "context window exceeded")));
    assertEquals(ProcessResult.STARTED, processModel(parentModelId, T1));
    processNext(parentId);

    // 失败事实保留；同一事务内启动 OVERFLOW 压缩并 durable wait。
    EntryPath afterFailure = path(parentId);
    TurnStartPayload overflowStart =
        assertInstanceOf(TurnStartPayload.class, afterFailure.head().payload());
    assertEquals(TurnStartReason.COMPACTION, overflowStart.reason());
    assertEquals(CompactionTrigger.OVERFLOW, overflowStart.compaction().trigger());

    UUID childThreadId = overflowStart.compaction().childThreadId();
    processNext(childThreadId);
    UUID childModelId = openChildModel(childThreadId);
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(
                providerResponse("summary after overflow", GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    processNext(childThreadId);
    processNext(parentId);
    processNext(parentId);

    // 压缩成功后的唯一一次 CONTINUATION 重试：先追加新的 SYSTEM 基线，摘要结果与保留尾部随后回放。
    EntryPath retryPath = path(parentId);
    TurnStartPayload retryStart =
        assertInstanceOf(TurnStartPayload.class, retryPath.head().payload());
    assertEquals(TurnStartReason.CONTINUATION, retryStart.reason());
    int baselineIndex = -1;
    int compactionIndex = -1;
    for (int i = 0; i < retryPath.entries().size(); i++) {
      EntryPayload payload = retryPath.entries().get(i).payload();
      if (payload instanceof SystemPayload system && system.baseline()) {
        baselineIndex = i;
      } else if (payload instanceof CompactionPayload) {
        compactionIndex = i;
      }
    }
    assertTrue(compactionIndex >= 0);
    assertTrue(baselineIndex > compactionIndex);
    assertTrue(baselineIndex < retryPath.entries().size() - 1);
    UUID retryModelId =
        findModelInvocationByTurn(parentId, retryPath.head().id()).orElseThrow().id();
    gateway.queue(
        new ModelGateway.Failed(
            new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "still too long")));
    assertEquals(ProcessResult.STARTED, processModel(retryModelId, T1));
    processNext(parentId);

    // 再次溢出：不规划第二次压缩，保留真实失败并停止。
    EntryPath stoppedPath = path(parentId);
    TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, stoppedPath.head().payload());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertFalse(end.continueModel());
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));
  }

  @Test
  void compactionChildOverflowFailsParentWithoutRecursionOrResidualWork() {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    int parentEntryCountBefore = path(parentId).entries().size();
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    processNext(child.childThreadId());

    // 子的模型调用真实经 ModelProcessor 发出，provider 报上下文超限（OVERFLOW 不可重试）。
    UUID childModelId = openChildModel(child.childThreadId());
    gateway.queue(
        new ModelGateway.Failed(
            new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "context window exceeded")));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    assertEquals(ModelInvocationStatus.FAILED, findModel(childModelId).status());
    assertFalse(hasWork(BuiltinWorkType.MODEL, childModelId));

    // 子结算失败回合：绝不因超限递归规划压缩子，也不残留 Work。
    processNext(child.childThreadId());
    assertNoRecursiveCompactionOnChild(child.childThreadId());
    assertFalse(hasWork(WorkTargetType.THREAD, child.childThreadId()));

    // JOIN 以失败回执冻结，父 THREAD 被唤醒。
    assertTrue(findJoin(child.joinInvocationId()).matched());
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));

    // 父结算：COMPACTION FAILED，不交付任何摘要，原历史上下文保持不变。
    processNext(parentId);
    EntryPath parentPath = path(parentId);
    assertEquals(parentEntryCountBefore + 3, parentPath.entries().size());
    assertEquals(child.turnStartEntryId(), parentPath.entries().get(parentEntryCountBefore).id());
    Entry failureEntry = parentPath.entries().get(parentEntryCountBefore + 1);
    assertInstanceOf(AssistantErrorPayload.class, failureEntry.payload());
    assertEquals(
        "COMPACTION_FAILED", ((AssistantErrorPayload) failureEntry.payload()).error().code());
    Entry endEntry = parentPath.head();
    assertInstanceOf(TurnEndPayload.class, endEntry.payload());
    TurnEndPayload endPayload = (TurnEndPayload) endEntry.payload();
    assertEquals(TurnEndOutcome.FAILED, endPayload.outcome());
    assertEquals(child.turnStartEntryId(), endPayload.turnStartEntryId());
    assertTrue(
        parentPath.entries().stream()
            .noneMatch(entry -> entry.payload() instanceof CompactionPayload));
    assertTrue(findModelInvocationByTurn(parentId, child.turnStartEntryId()).isEmpty());
    // 压缩失败不消费用户输入：父线程仍被唤醒去处理未消费的排队命令。
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));
    List<ThreadCommand> stillQueued =
        store.transaction(
            tx -> {
              tx.threads().lock(parentId);
              return tx.commands().loadQueued(parentId);
            });
    assertEquals(1, stillQueued.size());
  }

  /** 子第一次调用被输出上限截断：截断结果绝不冻结为成功回执，走同一调用的既有重试（同一 attempt 预算、计数不重置）；第二次合法 摘要才由父一次提交，且父只有一条压缩摘要。 */
  @Test
  void compactionChildTruncatedAttemptRetriesThenParentCommitsOneSummary() {
    retryPolicy = RETRY_ONCE;
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    processNext(child.childThreadId());
    UUID childModelId = openChildModel(child.childThreadId());

    // attempt 1：截断 final（LENGTH）→ INVALID_RESPONSE，绝不产生结果，也不交付父。
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(
                providerResponse("truncated partial summary", GenerationStopReason.LENGTH))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    ModelInvocation afterFirstAttempt = findModel(childModelId);
    assertEquals(ModelInvocationStatus.READY, afterFirstAttempt.status());
    assertEquals(1, afterFirstAttempt.attempt());
    assertNull(afterFirstAttempt.resultEntryId());
    assertEquals(1, afterFirstAttempt.failedAttempts().size());
    assertEquals(
        ProviderErrorKind.INVALID_RESPONSE,
        afterFirstAttempt.failedAttempts().getFirst().error().kind());
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));

    // attempt 2：合法摘要，attempt 计数不重置。
    String summary = "durable compacted summary";
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse(summary, GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    ModelInvocation afterSecondAttempt = findModel(childModelId);
    assertEquals(ModelInvocationStatus.SUCCEEDED, afterSecondAttempt.status());
    assertEquals(2, afterSecondAttempt.attempt());

    processNext(child.childThreadId());
    assertTrue(findJoin(child.joinInvocationId()).matched());
    processNext(parentId);

    EntryPath parentPath = path(parentId);
    assertInstanceOf(TurnEndPayload.class, parentPath.head().payload());
    assertEquals(
        TurnEndOutcome.COMPLETED, ((TurnEndPayload) parentPath.head().payload()).outcome());
    Entry summaryEntry = parentPath.entries().get(parentPath.entries().size() - 2);
    assertInstanceOf(CompactionPayload.class, summaryEntry.payload());
    assertEquals(summary, ((CompactionPayload) summaryEntry.payload()).summaryText());
    assertEquals(
        1,
        parentPath.entries().stream()
            .filter(entry -> entry.payload() instanceof CompactionPayload)
            .count());
    // 压缩成功不消费用户输入：父线程仍被唤醒去处理排队命令。
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));
    assertEquals(1, queuedCommandCount(parentId));
  }

  /** 截断重试耗尽：子 invocation FAILED、子回合 FAILED、父压缩 FAILED；旧的部分输出绝不作为摘要或部分报告交付，attempt 不被重置。 */
  @Test
  void compactionChildTruncationExhaustionFailsParentWithoutPartialSummary() {
    retryPolicy = RETRY_ONCE;
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    processNext(child.childThreadId());
    UUID childModelId = openChildModel(child.childThreadId());

    String partial = "partial text that must never surface";
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse(partial, GenerationStopReason.LENGTH))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse(partial, GenerationStopReason.LENGTH))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));

    ModelInvocation exhausted = findModel(childModelId);
    assertEquals(ModelInvocationStatus.FAILED, exhausted.status());
    assertEquals(2, exhausted.attempt());
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exhausted.error().kind());
    assertEquals(1, exhausted.failedAttempts().size());
    assertEquals(
        ProviderErrorKind.INVALID_RESPONSE, exhausted.failedAttempts().getFirst().error().kind());

    processNext(child.childThreadId());
    assertNoRecursiveCompactionOnChild(child.childThreadId());
    processNext(parentId);

    EntryPath parentPath = path(parentId);
    assertInstanceOf(TurnEndPayload.class, parentPath.head().payload());
    assertEquals(TurnEndOutcome.FAILED, ((TurnEndPayload) parentPath.head().payload()).outcome());
    assertTrue(
        parentPath.entries().stream()
            .noneMatch(entry -> entry.payload() instanceof CompactionPayload));
    assertFalse(containsText(parentPath, partial));
    assertFalse(hasWork(WorkTargetType.THREAD, child.childThreadId()));
    // 压缩失败不消费用户输入：父线程仍被唤醒去处理排队命令，且旧的部分输出绝不作为摘要交付。
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));
    assertEquals(1, queuedCommandCount(parentId));
  }

  /**
   * 意图：父 COMPACTION TURN_START 冻结的 outputBudget 是压缩子每一次请求的权威上限。子自身解析出的更大预算被收紧到冻结值， variant
   * 档位保留，TURN_START 冻结的实际预算与落库 spec 一致。
   */
  @Test
  void compactionChildFirstRequestBudgetIsCappedAndVariantRetentionPreserved() {
    ProviderCacheControl cacheControl =
        ProviderCacheControl.session(PromptCacheRetention.SHORT, "child-session");
    resolvedOutputTokens = 9000;
    resolvedCacheControl = cacheControl;
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    assertEquals(4096L, frozenOutputBudget(parentId));

    processNext(child.childThreadId());
    // 反证前提：resolver 确实给压缩子提出了更大的预算与会话级 cache（否则本用例不构成收紧证据）。
    assertTrue(observedResolvedSpecs.stream().anyMatch(item -> item.outputTokens() == 9000));
    assertTrue(
        observedResolvedSpecs.stream()
            .anyMatch(item -> cacheControl.retention() == item.variant().promptCacheRetention()));
    ModelRequestSpec spec = findModel(openChildModel(child.childThreadId())).requestSpec();
    assertEquals(4096, spec.outputTokens());
    assertEquals(PromptCacheRetention.SHORT, spec.variant().promptCacheRetention());
    assertEquals("Test system instruction.", spec.systemInstruction());
    // TURN_START 冻结的 maxOutputTokens 必须等于实际请求预算，绝不残留 resolver 提出的 9000。
    assertEquals(4096, childTurnStartMaxOutputTokens(child.childThreadId()));
  }

  /**
   * 意图：压缩子的工具 loop 续作回合（工具回合闭合后的 CONTINUATION 模型轮）同样只由 durable 冻结事实收紧——resolver 给出的预算低于父 冻结预算时保持
   * min 语义（绝不抬高到父预算），variant 档位保留，TURN_START 与实际 spec 一致。
   */
  @Test
  void compactionChildToolLoopContinuationTurnIsCappedAndVariantRetentionPreserved() {
    resolvedOutputTokens = 1024;
    resolvedCacheControl =
        ProviderCacheControl.session(PromptCacheRetention.SHORT, "child-session");
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    // 子第一条输入回合：真实工具调用 + 工具结果 + continueModel=true，形成工具 loop 的续作义务（不依赖工具执行器）。
    seedClosedToolLoopTurn(child.childThreadId());
    processNext(child.childThreadId());

    TurnStartPayload continuationStart =
        (TurnStartPayload) path(child.childThreadId()).openTurnStart().orElseThrow().payload();
    assertEquals(TurnStartReason.COMPACTION_BRANCH_CONTINUATION, continuationStart.reason());
    ModelRequestSpec spec = findModel(openChildModel(child.childThreadId())).requestSpec();
    assertEquals(1024, spec.outputTokens());
    assertEquals(1024, continuationStart.maxOutputTokens());
    assertEquals(PromptCacheRetention.SHORT, spec.variant().promptCacheRetention());
  }

  /** 纯空白 final（COMPLETE）同样不是可用摘要：绝不冻结成父 receipt，走同一调用的既有重试，第二次合法摘要才由父一次提交。 */
  @Test
  void compactionChildWhitespaceFinalRetriesThenParentCommitsOneSummary() {
    retryPolicy = RETRY_ONCE;
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    processNext(child.childThreadId());
    UUID childModelId = openChildModel(child.childThreadId());

    // attempt 1：纯空白 final → INVALID_RESPONSE，绝不产生结果，也不交付父。
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse("  \n ", GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    ModelInvocation afterFirstAttempt = findModel(childModelId);
    assertEquals(ModelInvocationStatus.READY, afterFirstAttempt.status());
    assertEquals(1, afterFirstAttempt.attempt());
    assertNull(afterFirstAttempt.resultEntryId());
    assertEquals(1, afterFirstAttempt.failedAttempts().size());
    assertEquals(
        ProviderErrorKind.INVALID_RESPONSE,
        afterFirstAttempt.failedAttempts().getFirst().error().kind());
    assertFalse(hasWork(WorkTargetType.THREAD, parentId));

    // attempt 2：合法摘要，attempt 计数不重置。
    String summary = "durable compacted summary";
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse(summary, GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    assertEquals(ModelInvocationStatus.SUCCEEDED, findModel(childModelId).status());

    processNext(child.childThreadId());
    assertTrue(findJoin(child.joinInvocationId()).matched());
    processNext(parentId);

    EntryPath parentPath = path(parentId);
    assertInstanceOf(TurnEndPayload.class, parentPath.head().payload());
    assertEquals(
        TurnEndOutcome.COMPLETED, ((TurnEndPayload) parentPath.head().payload()).outcome());
    Entry summaryEntry = parentPath.entries().get(parentPath.entries().size() - 2);
    assertInstanceOf(CompactionPayload.class, summaryEntry.payload());
    assertEquals(summary, ((CompactionPayload) summaryEntry.payload()).summaryText());
    assertEquals(
        1,
        parentPath.entries().stream()
            .filter(entry -> entry.payload() instanceof CompactionPayload)
            .count());
  }

  /** 纯空白 final 重试耗尽：子 invocation / 子回合 / 父压缩全部 FAILED，绝不交付空白或部分摘要，也不残留子 Work。 */
  @Test
  void compactionChildWhitespaceFinalExhaustionFailsParentWithoutPartialSummary() {
    retryPolicy = RETRY_ONCE;
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(store, OVER_THRESHOLD_USAGE);
    UUID parentId = baseline.threadId();
    seedUserCommand(parentId, "queued input");
    requestThreadWork(parentId);
    processNext(parentId);

    CompactionChild child = compactionChildOf(parentId);
    processNext(child.childThreadId());
    UUID childModelId = openChildModel(child.childThreadId());

    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse("   ", GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse("\n\n", GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));

    ModelInvocation exhausted = findModel(childModelId);
    assertEquals(ModelInvocationStatus.FAILED, exhausted.status());
    assertEquals(2, exhausted.attempt());
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exhausted.error().kind());
    assertEquals(1, exhausted.failedAttempts().size());
    assertEquals(
        ProviderErrorKind.INVALID_RESPONSE, exhausted.failedAttempts().getFirst().error().kind());

    processNext(child.childThreadId());
    assertNoRecursiveCompactionOnChild(child.childThreadId());
    processNext(parentId);

    EntryPath parentPath = path(parentId);
    assertInstanceOf(TurnEndPayload.class, parentPath.head().payload());
    assertEquals(TurnEndOutcome.FAILED, ((TurnEndPayload) parentPath.head().payload()).outcome());
    assertTrue(
        parentPath.entries().stream()
            .noneMatch(entry -> entry.payload() instanceof CompactionPayload));
    assertFalse(hasWork(WorkTargetType.THREAD, child.childThreadId()));
    // 压缩失败不消费用户输入：父线程仍被唤醒去处理未消费的排队命令。
    assertTrue(hasWork(WorkTargetType.THREAD, parentId));
    assertEquals(1, queuedCommandCount(parentId));
  }

  /**
   * Stop 关闭 owner 自有 COMPACTION turn 后，仍未收敛的 SETTLE_OWNER_TURN 压缩子必须继续把 owner 留给 RUNNING；外层
   * NOTIFY_PARENT 只能等压缩子真实退出确认后收敛，且 owner 的派生 cursor 必须推进，随后同一恢复输入才可接受。
   */
  @Test
  void stoppedCompactionOwnerWaitsForSummaryExitBeforeSettlingAndResuming() throws Throwable {
    HoldingModelGateway holdingGateway = new HoldingModelGateway();
    ExecutorService executionExecutor = null;
    ToolProcessor toolProcessor = null;
    ModelProcessor stoppingModelProcessor = null;
    Thread executionThread = null;
    Throwable primary = null;
    try {
      executionExecutor = Executors.newVirtualThreadPerTaskExecutor();
      toolProcessor = noOpToolProcessor();
      stoppingModelProcessor =
          new ModelProcessor(
              store,
              holdingGateway,
              event -> {},
              new ModelProcessorConfig(
                  () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(5)),
                  () -> NO_RETRY,
                  () -> Duration.ofSeconds(5),
                  ModelStreamConfig.DEFAULT,
                  null,
                  providerName -> ModelHttpErrorPolicy.DEFAULT),
              Clock.fixed(T1, ZoneOffset.UTC),
              scheduler,
              Runnable::run,
              executionExecutor,
              ExecutionExitTestSupport.lifecycle(store, Clock.fixed(T1, ZoneOffset.UTC)));
      HarnessRuntime stoppingRuntime =
          new HarnessRuntime(
              store,
              builtinRegistry(store, resolver),
              () -> new CompactionConfig(20_000),
              stoppingModelProcessor::cancel,
              toolProcessor::cancel);
      runtime = stoppingRuntime;
      modelProcessor = stoppingModelProcessor;
      PostgresqlThreadProcessorTestSupport.AdmittedRoot outer =
          PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(
              store, stoppingRuntime, "outer task");
      PostgresqlThreadProcessorTestSupport.closeAdmittedRoot(store, outer);
      UUID outerThreadId = outer.threadId();
      UUID ownerThreadId = UUID.randomUUID();
      UUID outerJoinId = UUID.randomUUID();
      NewThreadCommand ownerSource =
          new NewThreadCommand(
              new UserMessageCommandPayload(
                  AgentMessage.user("outer task"), outer.identity(), null),
              UUID.randomUUID());
      stoppingRuntime.spawn(
          new SpawnRequest(
              ownerThreadId,
              UUID.randomUUID(),
              branchSettings(),
              List.of(ownerSource),
              outerThreadId,
              store.transaction(tx -> tx.threads().find(outerThreadId).orElseThrow().headEntryId()),
              null,
              false,
              ThreadConstraints.NONE,
              ThreadKind.PLUGIN_TASK,
              JoinDelivery.NOTIFY_PARENT,
              SpawnRequest.Budget.unlimited(),
              outerJoinId,
              ownerSource.requestHash()),
          AcceptancePreflight.IDENTITY);

      seedOwnerCompactionHistory(ownerThreadId);
      seedUserCommand(ownerThreadId, "queued input");
      requestThreadWork(ownerThreadId);
      processNext(ownerThreadId);

      CompactionChild child = compactionChildOf(ownerThreadId);
      assertTrue(hasWork(WorkTargetType.THREAD, child.childThreadId()));
      processNext(child.childThreadId());
      UUID childModelId = openChildModel(child.childThreadId());
      assertEquals(ProcessResult.STARTED, processModel(childModelId, T1));
      assertTrue(holdingGateway.entered.await(5, TimeUnit.SECONDS), "model body must be entered");
      executionThread = holdingGateway.runner();
      assertNotNull(executionThread);

      long ownerVersionAtStop = version(ownerThreadId);
      stoppingRuntime.stopTurn(
          TurnControlCommands.stop(
              stoppingRuntime,
              new StopCommand(ownerThreadId, UUID.randomUUID(), ownerVersionAtStop)));
      boolean stopInterruptedBody = holdingGateway.interrupted.await(5, TimeUnit.SECONDS);

      ThreadSnapshot childHeld = snapshot(child.childThreadId());
      ThreadSnapshot ownerHeld = snapshot(ownerThreadId);
      ThreadJoin childJoinHeld = findJoin(child.joinInvocationId());
      ThreadJoin outerJoinHeld = stoppingRuntime.findJoin(outerJoinId).orElseThrow();
      int outerNotificationsHeld = notificationCount(outerThreadId);
      int incompleteChildJoinsHeld = countIncompleteChildJoins(ownerThreadId);
      List<ExecutionExitFact> unconfirmedHeld = loadUnconfirmedExecutions(child.childThreadId());
      UUID childExecutionId =
          unconfirmedHeld.isEmpty() ? null : unconfirmedHeld.getFirst().executionId();

      NewThreadCommand resumeCommand =
          new NewThreadCommand(
              new UserMessageCommandPayload(AgentMessage.user("resume")), UUID.randomUUID());
      AcceptCommandsCommand resumeRequest =
          new AcceptCommandsCommand(
              new AcceptCommandsTarget.Thread(ownerThreadId), List.of(resumeCommand));
      String resumeReason = null;
      boolean resumeAcceptedWhileHeld = false;
      try {
        stoppingRuntime.acceptCommands(resumeRequest, AcceptancePreflight.IDENTITY);
        resumeAcceptedWhileHeld = true;
      } catch (DomainException conflict) {
        assertEquals(DomainErrorCode.CONFLICT, conflict.code());
        resumeReason = conflict.reason();
      }

      ThreadSnapshot ownerBeforeSettings = snapshot(ownerThreadId);
      NewThreadCommand settingsCommand =
          new NewThreadCommand(
              new SetExecutionCommandPayload(branchSettings().execution()), UUID.randomUUID());
      AcceptCommandsCommand settingsRequest =
          new AcceptCommandsCommand(
              new AcceptCommandsTarget.Thread(
                  ownerThreadId,
                  ownerBeforeSettings.thread().headEntryId(),
                  ownerBeforeSettings.thread().nextCommandSequence()),
              List.of(settingsCommand));
      boolean settingsAccepted = false;
      Throwable settingsAcceptFailure = null;
      try {
        stoppingRuntime.acceptCommands(settingsRequest, AcceptancePreflight.IDENTITY);
        settingsAccepted = true;
      } catch (Throwable failure) {
        settingsAcceptFailure = failure;
      }
      boolean ownerSettingsWorkProcessed = false;
      Throwable settingsProcessFailure = null;
      if (settingsAccepted) {
        try {
          ownerSettingsWorkProcessed = processThreadWorkUntil(ownerThreadId);
        } catch (Throwable failure) {
          settingsProcessFailure = failure;
        }
      }
      ThreadSnapshot ownerAfterSettings = snapshot(ownerThreadId);
      boolean ownerStillStopped =
          ownerAfterSettings.thread().executionControl() == ThreadExecutionControl.STOPPED;
      boolean ownerWorkAfterSettings = hasWork(WorkTargetType.THREAD, ownerThreadId);
      long ownerVersionAfterSettings = ownerAfterSettings.thread().version();

      holdingGateway.release();
      boolean executionExited = executionThread.join(Duration.ofSeconds(5));
      ExecutionExitFact childExecutionAfter =
          childExecutionId == null
              ? null
              : store.transaction(tx -> tx.exits().find(childExecutionId).orElse(null));
      ThreadSnapshot childAfterExit = snapshot(child.childThreadId());
      ThreadJoin childJoinAfter = findJoin(child.joinInvocationId());
      ThreadJoin outerJoinAfter = stoppingRuntime.findJoin(outerJoinId).orElseThrow();
      int outerNotificationsAfter = notificationCount(outerThreadId);
      ThreadSnapshot ownerAfterExit = snapshot(ownerThreadId);
      long ownerVersionAfterExit = ownerAfterExit.thread().version();
      boolean ownerWorkAfterExit = hasWork(WorkTargetType.THREAD, ownerThreadId);

      boolean resumeAcceptedAfterExit = false;
      Throwable resumeAfterExitFailure = null;
      ThreadExecutionControl controlAfterResume = ownerAfterExit.thread().executionControl();
      try {
        stoppingRuntime.acceptCommands(resumeRequest, AcceptancePreflight.IDENTITY);
        resumeAcceptedAfterExit = true;
        controlAfterResume = snapshot(ownerThreadId).thread().executionControl();
      } catch (Throwable failure) {
        resumeAfterExitFailure = failure;
      }

      String observedResumeReason = resumeReason;
      boolean observedResumeAcceptedWhileHeld = resumeAcceptedWhileHeld;
      boolean observedSettingsAccepted = settingsAccepted;
      boolean observedResumeAcceptedAfterExit = resumeAcceptedAfterExit;
      ThreadExecutionControl observedControlAfterResume = controlAfterResume;
      Throwable observedSettingsAcceptFailure = settingsAcceptFailure;
      Throwable observedSettingsProcessFailure = settingsProcessFailure;
      Throwable observedResumeAfterExitFailure = resumeAfterExitFailure;
      boolean observedOwnerSettingsWorkProcessed = ownerSettingsWorkProcessed;

      assertAll(
          () -> assertTrue(stopInterruptedBody, "Stop must interrupt the held model body"),
          () -> assertEquals(1, unconfirmedHeld.size()),
          () -> assertEquals(ExecutionExitState.UNCONFIRMED, unconfirmedHeld.getFirst().state()),
          () -> assertTrue(childHeld.hasUnconfirmedExecution()),
          () ->
              assertEquals(
                  ThreadRuntimeStatus.EXIT_PENDING,
                  childHeld.runtimeStatus(),
                  "held summary body is no longer active, so its unconfirmed exit projects EXIT_PENDING"),
          () -> assertFalse(childJoinHeld.matched()),
          () ->
              assertEquals(
                  ThreadRuntimeStatus.RUNNING,
                  ownerHeld.runtimeStatus(),
                  "owner keeps a held summary obligation and must stay RUNNING"),
          () ->
              assertFalse(
                  outerJoinHeld.matched(),
                  "outer NOTIFY_PARENT must stay unmatched while the summary body is held"),
          () -> assertEquals(0, outerNotificationsHeld),
          () -> assertEquals(0, incompleteChildJoinsHeld),
          () -> assertEquals(HarnessConflictReason.EXIT_UNCONFIRMED.name(), observedResumeReason),
          () -> assertFalse(observedResumeAcceptedWhileHeld),
          () -> assertTrue(observedSettingsAccepted),
          () ->
              assertNull(
                  observedSettingsAcceptFailure,
                  () -> "SET accept failed: " + observedSettingsAcceptFailure),
          () ->
              assertNull(
                  observedSettingsProcessFailure,
                  () -> "SET processing failed: " + observedSettingsProcessFailure),
          () -> assertTrue(observedOwnerSettingsWorkProcessed),
          () -> assertTrue(ownerStillStopped),
          () -> assertFalse(ownerWorkAfterSettings),
          () -> assertTrue(executionExited),
          () ->
              assertTrue(
                  holdingGateway.releasedNormally,
                  "held body must finish after explicit release, not the gate timeout"),
          () -> assertNotNull(childExecutionAfter),
          () -> assertEquals(ExecutionExitState.STUDIO_EXITED, childExecutionAfter.state()),
          () -> assertEquals(ThreadRuntimeStatus.IDLE, childAfterExit.runtimeStatus()),
          () -> assertTrue(childJoinAfter.matched()),
          () -> assertTrue(outerJoinAfter.matched()),
          () -> assertEquals(1, outerNotificationsAfter),
          () -> assertEquals(ThreadRuntimeStatus.IDLE, ownerAfterExit.runtimeStatus()),
          () -> assertFalse(ownerWorkAfterExit),
          () ->
              assertEquals(
                  ownerVersionAfterSettings + 1,
                  ownerVersionAfterExit,
                  "settling the held summary must advance the owner version cursor exactly once"),
          () -> assertTrue(observedResumeAcceptedAfterExit),
          () ->
              assertNull(
                  observedResumeAfterExitFailure,
                  () -> "post-exit resume failed: " + observedResumeAfterExitFailure),
          () -> assertEquals(ThreadExecutionControl.RUNNABLE, observedControlAfterResume));
    } catch (Throwable failure) {
      primary = failure;
    } finally {
      List<Throwable> cleanupFailures =
          cleanup(
              holdingGateway,
              stoppingModelProcessor,
              toolProcessor,
              executionExecutor,
              executionThread);
      if (primary != null) {
        cleanupFailures.forEach(primary::addSuppressed);
        throw primary;
      }
      if (!cleanupFailures.isEmpty()) {
        Throwable first = cleanupFailures.getFirst();
        cleanupFailures.stream().skip(1).forEach(first::addSuppressed);
        throw first;
      }
    }
  }

  // ===== 压缩子驱动的真实模型执行辅助 =====

  private record CompactionChild(
      UUID childThreadId, UUID joinInvocationId, UUID turnStartEntryId) {}

  /** 读取父 Thread 上刚提交的压缩子事实：子 Thread、durable COMPACTION Join 与父压缩 TURN_START。 */
  private CompactionChild compactionChildOf(UUID parentId) {
    return store.transaction(
        tx -> {
          ThreadState parent = tx.threads().find(parentId).orElseThrow();
          EntryPath parentPath = tx.entries().loadPath(parent.headEntryId());
          Entry startEntry = parentPath.head();
          assertInstanceOf(TurnStartPayload.class, startEntry.payload());
          TurnStartPayload startPayload = (TurnStartPayload) startEntry.payload();
          assertNotNull(startPayload.compaction(), "compaction turn must own a compaction child");
          UUID childThreadId = startPayload.compaction().childThreadId();
          ThreadJoin join =
              tx.joins().find(startPayload.compaction().joinInvocationId()).orElseThrow();
          assertEquals(JoinDelivery.SETTLE_OWNER_TURN, join.delivery());
          return new CompactionChild(childThreadId, join.invocationId(), startEntry.id());
        });
  }

  /** 子 Thread 规划输入回合后 READY 的模型调用，全部经真实 ModelProcessor 执行。 */
  private UUID openChildModel(UUID childThreadId) {
    return store.transaction(
        tx -> {
          ThreadState child = tx.threads().find(childThreadId).orElseThrow();
          UUID childTurn =
              tx.entries().loadPath(child.headEntryId()).openTurnStart().orElseThrow().id();
          ModelInvocation invocation =
              builtin(store, tx).findModelInvocationByTurn(childThreadId, childTurn).orElseThrow();
          assertEquals(ModelInvocationStatus.READY, invocation.status());
          return invocation.id();
        });
  }

  /** 用真实 ModelProcessor 执行一次 READY 模型调用：网关按序返回排入的成功响应。 */
  private void runModelSuccess(UUID invocationId, String text) {
    gateway.queue(
        new ModelGateway.Succeeded(
            new ProviderCompletion(providerResponse(text, GenerationStopReason.COMPLETE))));
    assertEquals(ProcessResult.STARTED, processModel(invocationId, T1));
  }

  /** 普通 Turn 解析：默认沿用 branch settings 的默认请求，测试可覆盖预算与 cache 以观察压缩子的收紧。 */
  private ModelRequestSpec resolvedSpec(BranchSettings settings) {
    ModelRequestSpec base = requestFor(settings);
    if (resolvedOutputTokens == null && resolvedCacheControl == null) {
      return base;
    }
    ModelVariant variant =
        new ModelVariant(
            base.variant().id(),
            base.variant().reasoningEffort(),
            resolvedCacheControl != null
                ? resolvedCacheControl.retention()
                : base.variant().promptCacheRetention(),
            base.variant().protocolOptions());
    return new ModelRequestSpec(
        base.providerType(),
        base.model(),
        variant,
        resolvedOutputTokens != null ? resolvedOutputTokens : base.outputTokens(),
        base.systemInstruction(),
        base.toolBindings(),
        base.subagentBindings(),
        base.groupExecution(),
        base.systemSections(),
        base.imageInputTier());
  }

  /** 父路径上冻结的压缩输出预算。 */
  private long frozenOutputBudget(UUID parentId) {
    return store.transaction(
        tx -> {
          ThreadState parent = tx.threads().find(parentId).orElseThrow();
          TurnStartPayload start =
              (TurnStartPayload) tx.entries().find(parent.headEntryId()).orElseThrow().payload();
          assertNotNull(start.compaction(), "parent head must be a compaction turn start");
          return start.compaction().outputBudget();
        });
  }

  /** 子当前 open Turn 的 TURN_START 冻结输出预算。 */
  private int childTurnStartMaxOutputTokens(UUID childThreadId) {
    return store.transaction(
        tx -> {
          ThreadState child = tx.threads().find(childThreadId).orElseThrow();
          TurnStartPayload start =
              (TurnStartPayload)
                  tx.entries()
                      .loadPath(child.headEntryId())
                      .openTurnStart()
                      .orElseThrow()
                      .payload();
          assertNotNull(start.maxOutputTokens(), "open child turn must freeze maxOutputTokens");
          return start.maxOutputTokens();
        });
  }

  /**
   * Seeds a valid compaction input and its fixed failed tool result before planning continuation.
   */
  private void seedClosedToolLoopTurn(UUID childThreadId) {
    store.transaction(
        tx -> {
          ThreadState child = ThreadLifecycleCoordinator.lockThreadWithParent(tx, childThreadId);
          BranchSettings settings = tx.entries().loadPath(child.headEntryId()).baseSettings();
          TurnIdentity identity =
              tx.commands().listQueued(childThreadId).stream()
                  .filter(command -> command.sequence() == 1L)
                  .map(command -> (CustomMessageCommandPayload) command.payload())
                  .map(CustomMessageCommandPayload::identity)
                  .filter(Objects::nonNull)
                  .findFirst()
                  .orElseThrow();
          int outputBudget = child.constraints().maxOutputTokens();
          String callId = "call-1";
          UUID startId = tx.nextId();
          UUID inputId = tx.nextId();
          UUID assistantId = tx.nextId();
          UUID toolResultId = tx.nextId();
          UUID endId = tx.nextId();
          CustomMessagePayload instruction =
              new CustomMessagePayload(
                  CustomMessagePayload.CORE_CONTRIBUTOR_ID,
                  CustomMessagePayload.CORE_CUSTOM_TYPE,
                  CustomMessagePayload.CORE_RENDERER_KEY,
                  AgentMessage.user(
                      CompactionBranchPrompts.instruction(
                          child.constraints().maxOutputTokens().longValue())),
                  CustomMessagePayload.CORE_DETAILS_JSON);
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      child.sessionId(),
                      child.headEntryId(),
                      new TurnStartPayload(
                          TurnStartReason.COMPACTION_BRANCH_INPUT,
                          settings,
                          childThreadId,
                          CONTEXT_WINDOW,
                          outputBudget,
                          null,
                          null,
                          null,
                          identity),
                      T1));
          tx.entries().insert(new Entry(inputId, child.sessionId(), startId, instruction, T1));
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      child.sessionId(),
                      inputId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new ToolCallMessageContent(callId, "bash", "bash", "{}"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      toolResultId,
                      child.sessionId(),
                      assistantId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.TOOL,
                              List.of(
                                  new ToolResultMessageContent(
                                      callId,
                                      "bash",
                                      "bash",
                                      List.of(
                                          new TextMessageContent(
                                              CompactionBranchContract.TOOL_ERROR)),
                                      true,
                                      "{}"))),
                          null,
                          new ToolResultMetadata(
                              new UUID(0L, 8888L),
                              assistantId,
                              callId,
                              0,
                              ToolResultStatus.FAILED,
                              false,
                              null,
                              null,
                              "bash")),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      child.sessionId(),
                      toolResultId,
                      new TurnEndPayload(startId, TurnEndOutcome.COMPLETED, true, null, null),
                      T1));
          ThreadCommand childCommand =
              tx.commands().loadQueued(childThreadId).stream()
                  .filter(command -> command.sequence() == 1L)
                  .findFirst()
                  .orElseThrow();
          tx.commands().update(List.of(childCommand.markApplied(startId)));
          tx.threads().update(child.advanceHeadAndInputThroughSequence(endId, 1L, T1));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, childThreadId));
          return null;
        });
  }

  /** claim 一次 MODEL Work 并交给真实 ModelProcessor：模型调用按 provider 回调推进。 */
  private ProcessResult processModel(UUID invocationId, Instant now) {
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    assertEquals(invocationId, claim.target().id());
    return modelProcessor.process(claim);
  }

  private ModelInvocation findModel(UUID invocationId) {
    return store
        .transaction(tx -> builtin(store, tx).findModelInvocation(invocationId))
        .orElseThrow();
  }

  /** 压缩子在 OVERFLOW 后不得递归创建压缩子，也不得出现第二条压缩 TURN_START。 */
  private void assertNoRecursiveCompactionOnChild(UUID childThreadId) {
    assertEquals(0, countJoinsByParent(childThreadId));
    assertTrue(
        path(childThreadId).entries().stream()
            .noneMatch(
                entry ->
                    entry.payload() instanceof TurnStartPayload start
                        && start.reason() == TurnStartReason.COMPACTION));
  }

  private long countJoinsByParent(UUID parentThreadId) {
    try (Connection connection = PostgresqlHarnessStoreFixture.dataSource().getConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "select count(*) from harness_thread_join where parent_thread_id = ?")) {
      statement.setObject(1, parentThreadId);
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    } catch (SQLException error) {
      throw new IllegalStateException("cannot count joins by parent", error);
    }
  }

  private static boolean containsText(EntryPath path, String text) {
    return path.entries().stream()
        .filter(entry -> entry.payload() instanceof MessagePayload)
        .map(entry -> (MessagePayload) entry.payload())
        .flatMap(payload -> payload.message().contents().stream())
        .anyMatch(
            content ->
                content instanceof TextMessageContent textContent
                    && textContent.text().contains(text));
  }

  private static ProviderResponse providerResponse(String text, GenerationStopReason stopReason) {
    return new ProviderResponse(
        text,
        "",
        List.of(),
        stopReason,
        new ModelUsage(100L, 20L, 0L, 0L, Map.of(), 0L, 120L),
        "req-compaction-child",
        null,
        "{}");
  }

  /** body 进入后保持显式 gate；Stop 的 interrupt 只计数，不释放 gate，也不重置清理超时。 */
  private static final class HoldingModelGateway extends SingleModelGateway {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch interrupted = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile Thread runner;
    private volatile boolean releasedNormally;

    @Override
    public Admission admit(Execution execution) {
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          runner = Thread.currentThread();
          entered.countDown();
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
          while (true) {
            try {
              if (!release.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw new AssertionError("held model body gate was not released");
              }
              releasedNormally = true;
              break;
            } catch (InterruptedException ignored) {
              interrupted.countDown();
            }
          }
          Thread.interrupted();
          return new Succeeded(
              new ProviderCompletion(
                  providerResponse("held summary", GenerationStopReason.COMPLETE)));
        }

        @Override
        public void close() {}
      };
    }

    Thread runner() {
      return runner;
    }

    void release() {
      release.countDown();
    }
  }

  /** 脚本化子压缩 model gateway：按序返回排入的终态，并记录真实准入的执行以供请求断言。 */
  private static final class ScriptedChildGateway extends SingleModelGateway {
    private final Deque<Outcome> outcomes = new ArrayDeque<>();
    private final List<Execution> executions = new CopyOnWriteArrayList<>();

    void queue(Outcome outcome) {
      outcomes.add(outcome);
    }

    /** 已准入执行的 invocation 顺序：证明只有预期 Thread 的模型被真实执行。 */
    List<UUID> admittedInvocationIds() {
      return executions.stream().map(Execution::invocationId).toList();
    }

    /** 最近一次准入执行的请求：Provider 实际收到的消息。 */
    ProviderRequest lastRequest() {
      return executions.getLast().request();
    }

    @Override
    public Admission admit(Execution execution) {
      executions.add(execution);
      Outcome outcome = outcomes.poll();
      if (outcome == null) {
        throw new IllegalStateException("no queued gateway outcome");
      }
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          return outcome;
        }

        @Override
        public void close() {}
      };
    }
  }

  private record ClosedTurnBaseline(
      UUID sessionId,
      UUID rootEntryId,
      UUID turnStartEntryId,
      UUID userEntryId,
      UUID assistantEntryId,
      UUID turnEndEntryId,
      UUID threadId,
      TurnIdentity identity) {}

  private ClosedTurnBaseline seedCompactionReadyClosedTurn(HarnessStore store, ModelUsage usage) {
    ProviderResponse response =
        new ProviderResponse(
            "assistant reply",
            "",
            List.of(),
            GenerationStopReason.COMPLETE,
            usage,
            "req-1",
            null,
            "{}");
    String firstHistoricalUser = "historical user " + "h".repeat(50_000);
    PostgresqlThreadProcessorTestSupport.AdmittedRoot admitted =
        PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(store, runtime, firstHistoricalUser);
    TurnIdentity identity = admitted.identity();
    UUID turn1StartId = admitted.turnStartEntryId();
    return store.transaction(
        tx -> {
          UUID sessionId = admitted.sessionId();
          UUID rootEntryId = admitted.rootEntryId();
          UUID threadId = admitted.threadId();
          UUID turn1UserId = admitted.userEntryId();
          UUID turn1AssistantId = tx.nextId();
          UUID turn1EndId = tx.nextId();
          UUID turn2StartId = tx.nextId();
          UUID turn2UserId = tx.nextId();
          UUID turn2AssistantId = tx.nextId();
          UUID turn2EndId = tx.nextId();

          ThreadState thread = tx.threads().lock(threadId).orElseThrow();

          // The synthetic closed turn reuses the identity and user entry from real admission.
          tx.entries()
              .insert(
                  new Entry(
                      turn1AssistantId,
                      sessionId,
                      turn1UserId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new TextMessageContent(
                                      "historical assistant " + "a".repeat(50_000)))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn1EndId,
                      sessionId,
                      turn1AssistantId,
                      new TurnEndPayload(turn1StartId, TurnEndOutcome.COMPLETED, false, null, null),
                      T1));

          // turn2：长 USER + 短 ASSISTANT（携带越过阈值的 usage）
          tx.entries()
              .insert(
                  new Entry(
                      turn2StartId,
                      sessionId,
                      turn1EndId,
                      resolvedInputTurnStart(threadId, identity),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2UserId,
                      sessionId,
                      turn2StartId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.USER,
                              List.of(
                                  new TextMessageContent(
                                      "user asks a very long question" + "x".repeat(90_000)))),
                          null,
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2AssistantId,
                      sessionId,
                      turn2UserId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new TextMessageContent(response.text()))),
                          new AssistantMessageMetadata(response.stopReason(), response.usage()),
                          null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turn2EndId,
                      sessionId,
                      turn2AssistantId,
                      new TurnEndPayload(turn2StartId, TurnEndOutcome.COMPLETED, false, null, null),
                      T1));

          tx.threads().update(thread.advanceHeadAndInputThroughSequence(turn2EndId, 1L, T1));

          return new ClosedTurnBaseline(
              sessionId,
              rootEntryId,
              turn2StartId,
              turn2UserId,
              turn2AssistantId,
              turn2EndId,
              threadId,
              identity);
        });
  }

  private static OpeningTurn openingForInvalidBranch() {
    UUID actorId = UUID.randomUUID();
    var agent =
        new TurnIdentity.AgentSnapshot(
            UUID.randomUUID(), actorId, "1", "builtin", branchSettings(), "{}");
    return new OpeningTurn(
        actorId,
        UUID.randomUUID(),
        null,
        AgentMessage.user("invalid compaction fork"),
        agent,
        new TurnIdentity.Placement(UUID.randomUUID(), "/test"),
        "test-grant");
  }

  private static TurnStartPayload resolvedInputTurnStart(
      UUID ownerThreadId, TurnIdentity identity) {
    return new TurnStartPayload(
        TurnStartReason.INPUT,
        branchSettings(),
        ownerThreadId,
        CONTEXT_WINDOW,
        MAX_OUTPUT_TOKENS,
        null,
        null,
        null,
        identity);
  }

  /** 在基线历史之后追加一个以 compact 成功回执结束、仍要求续作的普通 INPUT turn。 */
  private void seedCompactToolTurn(UUID threadId, ClosedTurnBaseline baseline) {
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          UUID turnStart = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      baseline.sessionId(),
                      thread.headEntryId(),
                      resolvedInputTurnStart(threadId, baseline.identity()),
                      T1));
          UUID user = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      user,
                      baseline.sessionId(),
                      turnStart,
                      new MessagePayload(AgentMessage.user("please compact"), null, null),
                      T1));
          UUID assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      baseline.sessionId(),
                      user,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new ToolCallMessageContent(
                                      "call-compact", "compact", "compact", "{}"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                          null),
                      T1));
          UUID result = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      result,
                      baseline.sessionId(),
                      assistant,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.TOOL,
                              List.of(
                                  new ToolResultMessageContent(
                                      "call-compact",
                                      "compact",
                                      "compact",
                                      List.of(new TextMessageContent("compaction queued")),
                                      false,
                                      "{}"))),
                          null,
                          new ToolResultMetadata(
                              tx.nextId(),
                              assistant,
                              "call-compact",
                              0,
                              ToolResultStatus.SUCCEEDED,
                              false,
                              null,
                              null,
                              "compact")),
                      T1));
          UUID end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      baseline.sessionId(),
                      result,
                      new TurnEndPayload(turnStart, TurnEndOutcome.COMPLETED, true, null, null),
                      T1));
          tx.threads().update(thread.advanceHead(end, T1));
          return null;
        });
  }

  private UUID seedUserCommand(UUID threadId, String text) {
    ThreadState thread = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    if (thread.rootThreadId().equals(threadId)) {
      long sequence = thread.nextCommandSequence();
      PostgresqlThreadProcessorTestSupport.submitTurn(
          store, runtime, threadId, thread.headEntryId(), text);
      return store.transaction(
          tx -> {
            tx.threads().lock(threadId).orElseThrow();
            ThreadCommand command = tx.commands().find(threadId, sequence).orElseThrow();
            tx.work().delete(new WorkTarget(WorkTargetType.THREAD, threadId));
            return command.idempotencyKey();
          });
    }
    return store.transaction(
        tx -> {
          ThreadState child = tx.threads().lock(threadId).orElseThrow();
          TurnIdentity inheritedIdentity =
              tx.entries().loadPath(child.headEntryId()).entries().stream()
                  .filter(entry -> entry.payload() instanceof TurnStartPayload)
                  .map(entry -> (TurnStartPayload) entry.payload())
                  .filter(start -> start.ownerThreadId().equals(threadId))
                  .map(TurnStartPayload::identity)
                  .filter(Objects::nonNull)
                  .reduce((first, next) -> next)
                  .orElseThrow();
          UUID idempotencyKey = tx.nextId();
          long seq = child.nextCommandSequence();
          ThreadCommand command =
              new ThreadCommand(
                  threadId,
                  seq,
                  new UserMessageCommandPayload(AgentMessage.user(text), inheritedIdentity, null),
                  idempotencyKey,
                  CREATION_REQUEST_HASH,
                  null,
                  null,
                  null,
                  T1);
          tx.commands().insert(List.of(command));
          tx.threads().update(child.reserveCommandSequences(1, T1));
          return idempotencyKey;
        });
  }

  /** 在既有 Thread 上投递一条纯用户输入：纯 USER_MESSAGE 批次无 cursor，已收敛的 STOPPED 据此恢复 RUNNABLE。 */
  private void acceptUserMessage(UUID threadId, String text) {
    ThreadState thread = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    PostgresqlThreadProcessorTestSupport.submitTurn(
        store, runtime, threadId, thread.headEntryId(), text);
  }

  private void requestThreadWork(UUID threadId) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }

  private ClaimedWork processNext(UUID expectedThreadId) {
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    assertEquals(expectedThreadId, claim.target().id());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim));
    return claim;
  }

  private void startModel(UUID threadId) {
    store.transaction(
        tx -> {
          ThreadState thread = ThreadLifecycleCoordinator.lockThreadWithParent(tx, threadId);
          UUID turn =
              tx.entries().loadPath(thread.headEntryId()).openTurnStart().orElseThrow().id();
          ModelInvocation model =
              builtin(store, tx).findModelInvocationByTurn(threadId, turn).orElseThrow();
          assertEquals(ModelInvocationStatus.READY, model.status());
          builtin(store, tx).lockModelInvocation(model.id());
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          return null;
        });
  }

  private void finishModel(UUID threadId, String text) {
    ThreadSnapshot current = snapshot(threadId);
    if (current.generation() != null && current.generation().status() == GenerationStatus.READY) {
      startModel(threadId);
    }
    store.transaction(
        tx -> {
          ThreadState thread = ThreadLifecycleCoordinator.lockThreadWithParent(tx, threadId);
          UUID turn =
              tx.entries().loadPath(thread.headEntryId()).openTurnStart().orElseThrow().id();
          ModelInvocation model =
              builtin(store, tx).findModelInvocationByTurn(threadId, turn).orElseThrow();
          assertEquals(ModelInvocationStatus.RUNNING, model.status());
          builtin(store, tx).lockModelInvocation(model.id());
          ProviderResponse response =
              new ProviderResponse(
                  text,
                  "",
                  List.of(),
                  GenerationStopReason.COMPLETE,
                  new ModelUsage(100L, 20L, 0L, 0L, Map.of(), 0L, 120L),
                  "req-compaction-child",
                  null,
                  "{}");
          builtin(store, tx)
              .updateModelInvocation(model.succeed(response, model.streamCheckpoint(), T1));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }

  private ThreadSnapshot snapshot(UUID threadId) {
    return runtime.getThreadSnapshot(threadId);
  }

  private EntryPath path(UUID threadId) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().find(threadId).orElseThrow();
          return tx.entries().loadPath(thread.headEntryId());
        });
  }

  private int queuedCommandCount(UUID threadId) {
    return store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          return tx.commands().loadQueued(threadId).size();
        });
  }

  private boolean hasWork(WorkTargetType type, UUID targetId) {
    return store.<Boolean>transaction(
        tx -> tx.work().find(new WorkTarget(type, targetId)).isPresent());
  }

  private ThreadJoin findJoin(UUID invocationId) {
    return store.transaction(tx -> tx.joins().find(invocationId)).orElseThrow();
  }

  private Optional<ModelInvocation> findModelInvocationByTurn(UUID threadId, UUID turnStartId) {
    return store.transaction(
        tx -> builtin(store, tx).findModelInvocationByTurn(threadId, turnStartId));
  }

  private static ModelRequestSpec requestFor(BranchSettings settings) {
    ModelSelection model = BuiltinExecution.model(settings.execution());
    return new ModelRequestSpec(
        ProviderType.OPENAI,
        new ModelDescriptor(
            "provider",
            model.modelName(),
            model.modelName(),
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false),
        new ModelVariant(model.variant(), null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of(),
        null,
        Map.of("system", "Test system instruction."),
        ImageInputTier.P1080);
  }
}
