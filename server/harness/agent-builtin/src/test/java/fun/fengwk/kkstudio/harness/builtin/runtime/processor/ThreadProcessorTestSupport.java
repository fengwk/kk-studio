package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe.wrap;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * ThreadProcessor 测试共享基座：InMemoryBuiltinHarnessStore + fake TurnResolver + 可变时钟 + 种子与断言 helper。
 *
 * <p>每条链按 store 约束原子种子：Session + ROOT +（TURN_START + USER/ASSISTANT/TURN_END）+
 * Thread；ModelInvocation 只能以 READY/attempt=0 插入且 requestHead 必须等于 Thread 当前 head，terminal 状态通过共享
 * transition 逐级推进； ToolInvocation 只能以 READY/attempt=0/approval=null 插入，call/binding 由基座固定绑定 bash
 * tool。
 */
public final class ThreadProcessorTestSupport {

  public static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  static final Long OWNER_THREAD_ID = id(1);
  static final EnvironmentId ENV_ID = EnvironmentId.parse("1101");
  public static final ProcessorLeaseConfig LEASE_CONFIG =
      new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(5));
  static final Duration RESOLVE_FAILURE_DELAY = Duration.ofSeconds(7);

  /** 测试请求统一的冻结上下文窗口。 */
  static final int CONTEXT_WINDOW = 100_000;

  /** 测试请求统一的冻结最大输出。 */
  static final int MAX_OUTPUT_TOKENS = 16_384;

  /** 测试用默认压缩配置（20_000 保留，无 fallback）。 */
  static final CompactionConfig COMPACTION_CONFIG = new CompactionConfig(20_000);

  /** 测试种子线程的合法 64 位小写 SHA-256 creation request hash（非 accept 路径的固定身份键）。 */
  public static final String CREATION_REQUEST_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private ThreadProcessorTestSupport() {}

  /** 构造有合法 creationRequestHash 的 ThreadState：name 固定 root 名、version 0 / nextCommandSequence 1。 */
  public static ThreadState threadState(
      Long threadId, Long sessionId, Long headEntryId, Instant now) {
    return threadState(threadId, sessionId, headEntryId, "main", now, ThreadKind.USER, null);
  }

  public static ThreadState threadState(
      Long threadId,
      Long sessionId,
      Long headEntryId,
      Instant now,
      ThreadKind kind,
      Integer maxOutputTokens) {
    return threadState(threadId, sessionId, headEntryId, "main", now, kind, maxOutputTokens);
  }

  /** 指定名称的 root ThreadState：同一 Session 内的额外根必须使用不同名称。 */
  public static ThreadState threadState(
      Long threadId, Long sessionId, Long headEntryId, String name, Instant now) {
    return threadState(threadId, sessionId, headEntryId, name, now, ThreadKind.USER, null);
  }

  private static ThreadState threadState(
      Long threadId,
      Long sessionId,
      Long headEntryId,
      String name,
      Instant now,
      ThreadKind kind,
      Integer maxOutputTokens) {
    return new ThreadState(
        threadId,
        sessionId,
        null,
        headEntryId,
        (kind == ThreadKind.USER ? CREATION_REQUEST_HASH : null),
        name,
        threadId,
        null,
        kind,
        maxOutputTokens,
        ThreadExecutionControl.RUNNABLE,
        0L,
        1L,
        0L,
        now,
        now);
  }

  // -----------------------------------------------------------------------------------------------
  // ids / fixtures（标识 / 测试基座）
  // -----------------------------------------------------------------------------------------------

  record Baseline(Long sessionId, Long rootEntryId, Long threadId) {}

  public record OpenTurnBaseline(
      Long sessionId, Long rootEntryId, Long turnStartEntryId, Long userEntryId, Long threadId) {}

  record ClosedTurnBaseline(
      Long sessionId,
      Long rootEntryId,
      Long turnStartEntryId,
      Long userEntryId,
      Long assistantEntryId,
      Long turnEndEntryId,
      Long threadId) {}

  record HistoricalBaseline(
      Long sessionId,
      Long rootEntryId,
      Long turnStartEntryId,
      Long userEntryId,
      Long assistantEntryId,
      Long headEntryId,
      Long threadId) {}

  /** Session + ROOT + Thread（head 指向 ROOT）。 */
  static Baseline seedBaseline(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
          tx.entries()
              .insert(
                  new Entry(rootEntryId, sessionId, null, new RootPayload(branchSettings()), NOW));
          tx.threads().insert(threadState(threadId, sessionId, rootEntryId, NOW));
          return new Baseline(sessionId, rootEntryId, threadId);
        });
  }

  /** Seed a structural open-turn history using the identity minted by actual Harness admission. */
  public static OpenTurnBaseline seedOpenInputTurn(InMemoryBuiltinHarnessStore store) {
    return seedOpenInputTurn(store, List.of());
  }

  static OpenTurnBaseline seedOpenInputTurn(
      InMemoryBuiltinHarnessStore store, List<ToolBinding> toolBindings) {
    return seedOpenInputTurn(store, threadId -> resolvedInputTurnStart(threadId, toolBindings));
  }

  static OpenTurnBaseline seedOpenInputTurn(
      InMemoryBuiltinHarnessStore store, Function<Long, TurnStartPayload> turnStartFactory) {
    Baseline baseline = seedBaseline(store);
    AcceptedTestInput accepted = submitTestInput(store, baseline.threadId(), "hello");
    return materializeAcceptedInput(store, baseline, accepted, "hello", turnStartFactory);
  }

  private static OpenTurnBaseline materializeAcceptedInput(
      InMemoryBuiltinHarnessStore store,
      Baseline baseline,
      AcceptedTestInput accepted,
      String text,
      Function<Long, TurnStartPayload> turnStartFactory) {
    return store.transaction(
        tx -> {
          tx.sessions().lockForKeyShare(baseline.sessionId()).orElseThrow();
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          TurnStartPayload template = turnStartFactory.apply(thread.id());
          TurnStartPayload start =
              new TurnStartPayload(
                  template.reason(),
                  template.settings(),
                  template.ownerThreadId(),
                  accepted.identity());
          Long turnStartEntryId = tx.nextId();
          Long userEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      turnStartEntryId, baseline.sessionId(), thread.headEntryId(), start, NOW));
          tx.entries()
              .insert(
                  new Entry(
                      userEntryId,
                      baseline.sessionId(),
                      turnStartEntryId,
                      userMessagePayload(text),
                      NOW));
          ThreadCommand admitted =
              tx.commands().loadQueued(thread.id()).stream()
                  .filter(command -> command.idempotencyKey().equals(accepted.idempotencyKey()))
                  .findFirst()
                  .orElseThrow();
          tx.commands().update(List.of(admitted.markApplied(turnStartEntryId)));
          tx.threads()
              .update(
                  thread.advanceHeadAndInputThroughSequence(userEntryId, admitted.sequence(), NOW));
          tx.work().delete(new WorkTarget(WorkTargetType.THREAD, thread.id()));
          return new OpenTurnBaseline(
              baseline.sessionId(),
              baseline.rootEntryId(),
              turnStartEntryId,
              userEntryId,
              thread.id());
        });
  }

  private record AcceptedTestInput(TurnIdentity identity, UUID idempotencyKey) {}

  private static AcceptedTestInput submitTestInput(
      InMemoryBuiltinHarnessStore store, Long threadId, String text) {
    Long actorId = id(42);
    Long agentId = TEST_AGENT_ID;
    UUID idempotencyKey = UUID.randomUUID();
    TestTurnInputs inputs = new TestTurnInputs(actorId);
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                List.of(
                    HarnessRuntimeTestSupport.driver(
                        store, (id, sessionId, path, preparationJson) -> null))),
            () -> COMPACTION_CONFIG);
    ThreadState thread = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    runtime.submitTurn(
        new TurnCommand.Start(
            threadId,
            actorId,
            idempotencyKey,
            thread.headEntryId(),
            null,
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))),
            inputs.agent(agentId, null),
            inputs.placement(thread.sessionId()),
            id(999)),
        AcceptancePreflight.IDENTITY);
    return new AcceptedTestInput(runtime.findActiveTurn(threadId).orElseThrow(), idempotencyKey);
  }

  /** Closed historical turn seeded on top of an admitted input identity. */
  static ClosedTurnBaseline seedClosedTurn(
      InMemoryBuiltinHarnessStore store, boolean continueModel) {
    OpenTurnBaseline open = seedOpenInputTurn(store);
    return store.transaction(
        tx -> {
          tx.sessions().lockForKeyShare(open.sessionId()).orElseThrow();
          ThreadState thread = tx.threads().lock(open.threadId()).orElseThrow();
          Long assistantEntryId = tx.nextId();
          Long turnEndEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      open.sessionId(),
                      open.userEntryId(),
                      assistantPayload(List.of()),
                      NOW));
          tx.entries()
              .insert(
                  new Entry(
                      turnEndEntryId,
                      open.sessionId(),
                      assistantEntryId,
                      new TurnEndPayload(
                          open.turnStartEntryId(), TurnEndOutcome.COMPLETED, continueModel, null),
                      NOW));
          tx.threads()
              .update(
                  thread.advanceHeadAndInputThroughSequence(
                      turnEndEntryId, thread.inputThroughSequence(), NOW));
          return new ClosedTurnBaseline(
              open.sessionId(),
              open.rootEntryId(),
              open.turnStartEntryId(),
              open.userEntryId(),
              assistantEntryId,
              turnEndEntryId,
              open.threadId());
        });
  }

  /** Historical tool transcript on top of an input identity admitted by HarnessRuntime. */
  static HistoricalBaseline seedHistoricalOpenTurn(
      InMemoryBuiltinHarnessStore store, int toolCalls, int presentResults) {
    if (presentResults < 0 || presentResults > toolCalls) {
      throw new IllegalArgumentException("presentResults must be within toolCalls");
    }
    OpenTurnBaseline open = seedOpenInputTurn(store);
    return store.transaction(
        tx -> {
          tx.sessions().lockForKeyShare(open.sessionId()).orElseThrow();
          ThreadState thread = tx.threads().lock(open.threadId()).orElseThrow();
          List<String> callIds = new ArrayList<>();
          for (int i = 0; i < toolCalls; i++) {
            callIds.add("call-" + i);
          }
          Long assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      open.sessionId(),
                      open.userEntryId(),
                      assistantPayload(callIds),
                      NOW));
          Long headEntryId = assistantEntryId;
          for (int callIndex = 0; callIndex < presentResults; callIndex++) {
            Long resultId = tx.nextId();
            tx.entries()
                .insert(
                    new Entry(
                        resultId,
                        open.sessionId(),
                        headEntryId,
                        realToolResultPayload(
                            tx.nextId(), assistantEntryId, callIndex, "call-" + callIndex),
                        NOW));
            headEntryId = resultId;
          }
          tx.threads()
              .update(
                  thread.advanceHeadAndInputThroughSequence(
                      headEntryId, thread.inputThroughSequence(), NOW));
          return new HistoricalBaseline(
              open.sessionId(),
              open.rootEntryId(),
              open.turnStartEntryId(),
              open.userEntryId(),
              assistantEntryId,
              headEntryId,
              open.threadId());
        });
  }

  /** 在已有 Session 上新建第二个 Thread，head 指向共享的历史 assistant Entry。 */
  static HistoricalBaseline seedSecondThreadAtHistoricalAssistant(
      InMemoryBuiltinHarnessStore store, Long sessionId, Long assistantEntryId) {
    return store.transaction(
        tx -> {
          Long threadId = tx.nextId();
          tx.threads().insert(threadState(threadId, sessionId, assistantEntryId, "second", NOW));
          return new HistoricalBaseline(
              sessionId,
              TestIds.id(1_000_000L),
              TestIds.id(1_000_001L),
              TestIds.id(1_000_002L),
              assistantEntryId,
              assistantEntryId,
              threadId);
        });
  }

  /**
   * Real standalone user input goes through admission; structural queued-command tests keep raw
   * seeds.
   */
  static UUID seedCommand(
      InMemoryBuiltinHarnessStore store, Long threadId, ThreadCommandPayload payload) {
    return seedCommand(store, threadId, payload, null);
  }

  static UUID seedCommand(
      InMemoryBuiltinHarnessStore store,
      Long threadId,
      ThreadCommandPayload payload,
      ExecutionSelection modelOverride) {
    if (payload instanceof UserMessageCommandPayload message && message.identity() == null) {
      ThreadState thread = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
      if (thread.id().equals(thread.rootThreadId())) {
        Long actorId = id(42);
        Long agentId = TEST_AGENT_ID;
        UUID idempotencyKey = UUID.randomUUID();
        TestTurnInputs inputs = new TestTurnInputs(actorId);
        HarnessRuntime runtime =
            new HarnessRuntime(
                store,
                new DriverRegistry(
                    List.of(
                        HarnessRuntimeTestSupport.driver(
                            store, (id, sessionId, path, preparationJson) -> null))),
                () -> COMPACTION_CONFIG);
        TurnIdentity active = runtime.findActiveTurn(threadId).orElse(null);
        if (active != null && actorId.equals(active.actorId())) {
          runtime.submitTurn(
              new TurnCommand.Append(
                  threadId, actorId, idempotencyKey, active.controlId(), message.message()),
              AcceptancePreflight.IDENTITY);
          return idempotencyKey;
        }
        EntryPayload headPayload = path(store, threadId).head().payload();
        boolean closedBoundary =
            headPayload instanceof RootPayload
                || (headPayload instanceof TurnEndPayload end && !end.continueModel());
        boolean noQueuedCommands =
            store.transaction(tx -> tx.commands().listQueued(threadId).isEmpty());
        if (closedBoundary && noQueuedCommands && active == null) {
          runtime.submitTurn(
              new TurnCommand.Start(
                  threadId,
                  actorId,
                  idempotencyKey,
                  thread.headEntryId(),
                  modelOverride,
                  message.message(),
                  inputs.agent(agentId, null),
                  inputs.placement(thread.sessionId()),
                  id(999)),
              AcceptancePreflight.IDENTITY);
          return idempotencyKey;
        }
      }
      throw new IllegalArgumentException(
          "user input requires production admission or an explicitly admitted structural identity");
    }
    return seedCommandWithoutIdentity(store, threadId, payload);
  }

  /**
   * Admit input on a real test root and reuse its frozen execution facts for the structural child
   * command.
   */
  static UUID seedChildCommand(
      InMemoryBuiltinHarnessStore store, Long threadId, UserMessageCommandPayload payload) {
    OpenTurnBaseline admitted = seedOpenInputTurn(store);
    return seedCommandWithIdentity(store, threadId, payload, admittedIdentity(store, admitted));
  }

  /**
   * Insert structural user input with execution facts from a real admission, never an injected
   * identity.
   */
  static UUID seedCommandWithIdentity(
      InMemoryBuiltinHarnessStore store,
      Long threadId,
      UserMessageCommandPayload payload,
      TurnIdentity identity) {
    if (payload.identity() != null || identity == null) {
      throw new IllegalArgumentException(
          "structural fixture input requires an identity obtained from admission");
    }
    return seedCommandWithoutIdentity(
        store, threadId, new UserMessageCommandPayload(payload.message(), identity, null, null));
  }

  static TurnIdentity admittedIdentity(
      InMemoryBuiltinHarnessStore store, OpenTurnBaseline baseline) {
    return turnIdentity(store, baseline.turnStartEntryId());
  }

  static TurnIdentity turnIdentity(InMemoryBuiltinHarnessStore store, Long turnStartEntryId) {
    return store.transaction(
        tx ->
            ((TurnStartPayload) tx.entries().find(turnStartEntryId).orElseThrow().payload())
                .identity());
  }

  /** Explicit raw seed for historical/structural commands and identity-rejection regressions. */
  static UUID seedCommandWithoutIdentity(
      InMemoryBuiltinHarnessStore store, Long threadId, ThreadCommandPayload payload) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          UUID idempotencyKey = UUID.randomUUID();
          long sequence = thread.nextCommandSequence();
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          threadId,
                          sequence,
                          payload,
                          idempotencyKey,
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          NOW)));
          tx.threads().update(thread.reserveCommandSequences(1, NOW));
          return idempotencyKey;
        });
  }

  private record TestTurnInputs(Long actorId) {
    public TurnIdentity.AgentRef agent(Long agentId, ExecutionSelection modelOverride) {
      return new TurnIdentity.AgentRef(agentId, actorId, "builtin");
    }

    public TurnIdentity.Placement placement(Long sessionId) {
      return new TurnIdentity.Placement(ENV_ID.value(), id(998), "/");
    }
  }

  /** 在一条已存在 Thread 上请求 THREAD Work（模拟 enqueue 侧）。 */
  static void requestThreadWork(InMemoryBuiltinHarnessStore store, Long threadId) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }

  /** 原子种子一条完整 Tool 链：open Turn + ASSISTANT(calls) + terminal ModelInvocation + ToolInvocation。 */
  record ToolChain(
      OpenTurnBaseline turn,
      Long assistantEntryId,
      Long modelInvocationId,
      List<Long> toolInvocationIds) {}

  static ToolChain seedToolChain(
      InMemoryBuiltinHarnessStore store,
      List<String> callIds,
      ModelInvocationStatus modelStatus,
      List<ToolInvocationStatus> toolStatuses) {
    if (toolStatuses.size() != callIds.size()) {
      throw new IllegalArgumentException("toolStatuses must match callIds");
    }
    OpenTurnBaseline turn = seedOpenInputTurn(store, tooledRequest(List.of("bash")).toolBindings());
    ModelRequestSpec requestSpec = tooledRequest(List.of("bash"));
    ProviderResponse response = successResponse(callIds, "bash");
    Long modelId =
        seedModelInvocation(
            store,
            turn.threadId(),
            turn.turnStartEntryId(),
            turn.userEntryId(),
            modelStatus,
            requestSpec,
            response,
            null);
    // live attached fixture：assistant Entry 必须由同一 frozen request + ProviderResponse 经 mapper 生成，
    // 与 validateAttached 的完整 payload 校验保持一致。
    ModelSelection selection =
        ModelSelection.model(requestSpec.model().modelRef(), requestSpec.variant().id());
    Long assistantEntryId =
        insertAssistantPayload(
            store,
            turn,
            new BuiltinHistoryPayloadMapper()
                .assistantPayload(response, requestSpec.toolBindings(), selection, NOW, null));
    if (modelStatus == ModelInvocationStatus.SUCCEEDED) {
      transitionModel(store, modelId, m -> m.attachResultEntry(assistantEntryId, NOW));
    }
    List<Long> toolIds = new ArrayList<>();
    for (int callIndex = 0; callIndex < callIds.size(); callIndex++) {
      toolIds.add(
          seedToolInvocation(
              store,
              turn.threadId(),
              turn.turnStartEntryId(),
              assistantEntryId,
              callIndex,
              callIds.get(callIndex),
              toolStatuses.get(callIndex)));
    }
    return new ToolChain(turn, assistantEntryId, modelId, toolIds);
  }

  /** 在 open Turn 的 head 后插入 ASSISTANT(calls) Entry 并推进 Thread head（seedToolChain 的构成片段）。 */
  static Long insertAssistantWithCalls(
      InMemoryBuiltinHarnessStore store, OpenTurnBaseline turn, List<String> callIds) {
    return store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId());
          Long id = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      id, turn.sessionId(), turn.userEntryId(), assistantPayload(callIds), NOW));
          tx.threads()
              .update(tx.threads().find(turn.threadId()).orElseThrow().advanceHead(id, NOW));
          return id;
        });
  }

  /**
   * 在 open Turn 的 head 后插入指定 payload 的 ASSISTANT Entry 并推进 Thread head（live attached fixture 专用）。
   */
  static Long insertAssistantPayload(
      InMemoryBuiltinHarnessStore store, OpenTurnBaseline turn, EntryPayload payload) {
    return store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId());
          Long id = tx.nextId();
          tx.entries().insert(new Entry(id, turn.sessionId(), turn.userEntryId(), payload, NOW));
          tx.threads()
              .update(tx.threads().find(turn.threadId()).orElseThrow().advanceHead(id, NOW));
          return id;
        });
  }

  /**
   * 合法 attached SUCCEEDED tool-phase 的 (assistant, model) 对：assistant 经 mapper 与同一 request/response
   * 全等。
   */
  record SeededToolPhase(Long modelInvocationId, Long assistantEntryId) {}

  /** 原子种子合法 SUCCEEDED tool-phase model + mapper 派生 assistant（strict attach 校验要求全等），返回二者 id。 */
  static SeededToolPhase seedSucceededToolPhase(
      InMemoryBuiltinHarnessStore store, OpenTurnBaseline turn, List<String> callIds) {
    ModelRequestSpec requestSpec = tooledRequest(List.of("bash"));
    ProviderResponse response = successResponse(callIds, "bash");
    Long modelId =
        seedModelInvocation(
            store,
            turn.threadId(),
            turn.turnStartEntryId(),
            turn.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            requestSpec,
            response,
            null);
    ModelSelection selection =
        ModelSelection.model(requestSpec.model().modelRef(), requestSpec.variant().id());
    Long assistantEntryId =
        insertAssistantPayload(
            store,
            turn,
            new BuiltinHistoryPayloadMapper()
                .assistantPayload(response, requestSpec.toolBindings(), selection, NOW, null));
    transitionModel(store, modelId, m -> m.attachResultEntry(assistantEntryId, NOW));
    return new SeededToolPhase(modelId, assistantEntryId);
  }

  /**
   * 插入 READY ModelInvocation（requestHead 必须等于 Thread 当前 head）并把状态推进到 {@code status}（terminal 且
   * resultEntryId 仍 null）。
   */
  static Long seedModelInvocation(
      InMemoryBuiltinHarnessStore store,
      Long threadId,
      Long turnStartEntryId,
      Long basisEntryId,
      ModelInvocationStatus status,
      ModelRequestSpec requestSpec,
      ProviderResponse response,
      ModelInvocationError error) {
    Long modelId =
        store.transaction(
            tx -> {
              tx.threads().lock(threadId);
              Long id = tx.nextId();
              builtin(store, tx)
                  .insertModelInvocation(
                      new ModelInvocation(
                          id,
                          threadId,
                          turnStartEntryId,
                          basisEntryId,
                          requestSpec,
                          ModelInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          null,
                          List.of(),
                          NOW,
                          NOW,
                          null,
                          null));
              return id;
            });
    switch (status) {
      case READY -> {}
      case SUCCEEDED -> {
        transitionModel(store, modelId, m -> m.markRunning(NOW));
        transitionModel(store, modelId, m -> m.succeed(response, m.streamCheckpoint(), NOW));
      }
      case FAILED -> transitionModel(store, modelId, m -> m.fail(error, NOW));
      case CANCELLED -> transitionModel(store, modelId, m -> m.cancel(error, NOW));
      case UNKNOWN -> {
        transitionModel(store, modelId, m -> m.markRunning(NOW));
        transitionModel(store, modelId, m -> m.unknown(error, m.streamCheckpoint(), NOW));
      }
      default -> throw new IllegalArgumentException("unsupported seeded status " + status);
    }
    return modelId;
  }

  /** 插入 READY ToolInvocation 并把状态推进到 {@code status}。 */
  static Long seedToolInvocation(
      InMemoryBuiltinHarnessStore store,
      Long threadId,
      Long turnStartEntryId,
      Long assistantEntryId,
      int callIndex,
      String callId,
      ToolInvocationStatus status) {
    Long toolId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              ToolInvocationRequest request = toolRequest(callId);
              tx.tools()
                  .insert(
                      List.of(
                          new ToolInvocation(
                              id,
                              threadId,
                              turnStartEntryId,
                              assistantEntryId,
                              callIndex,
                              request.call(),
                              request.binding(),
                              ToolInvocationStatus.READY,
                              0,
                              null,
                              null,
                              null,
                              NOW,
                              NOW,
                              null)));
              return id;
            });
    switch (status) {
      case READY -> {}
      case SUCCEEDED -> {
        transitionTool(store, toolId, t -> t.markApprovalNotRequired(NOW));
        transitionTool(store, toolId, t -> t.markRunning(NOW));
        transitionTool(store, toolId, t -> t.succeed(successToolResult(callId), NOW));
      }
      case FAILED -> transitionTool(
          store, toolId, t -> t.fail(new ToolInvocationError("FAILED", "tool failed"), NOW));
      case CANCELLED -> transitionTool(
          store,
          toolId,
          t -> t.cancel(new ToolInvocationError("CANCELLED", "tool cancelled"), NOW));
      case UNKNOWN -> {
        transitionTool(store, toolId, t -> t.markApprovalNotRequired(NOW));
        transitionTool(store, toolId, t -> t.markRunning(NOW));
        transitionTool(
            store, toolId, t -> t.unknown(new ToolInvocationError("UNKNOWN", "tool unknown"), NOW));
      }
      default -> throw new IllegalArgumentException("unsupported seeded status " + status);
    }
    return toolId;
  }

  static Long seedReadyToolInvocation(
      InMemoryBuiltinHarnessStore store,
      Long threadId,
      Long turnStartEntryId,
      Long assistantEntryId,
      int callIndex,
      ToolCall call,
      ToolBinding binding) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          tx.tools()
              .insert(
                  List.of(
                      new ToolInvocation(
                          id,
                          threadId,
                          turnStartEntryId,
                          assistantEntryId,
                          callIndex,
                          call,
                          binding,
                          ToolInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          NOW,
                          NOW,
                          null)));
          return id;
        });
  }

  private static final Duration THREAD_LEASE = Duration.ofSeconds(60);

  public static ClaimedWork claimThreadWork(InMemoryBuiltinHarnessStore store, Long threadId) {
    return claimThreadWork(store, threadId, THREAD_LEASE);
  }

  public static ClaimedWork claimThreadWork(
      InMemoryBuiltinHarnessStore store, Long threadId, Instant expectedNow) {
    ClaimedWork claim = claimThreadWork(store, threadId);
    assertEquals(expectedNow.plus(THREAD_LEASE), claim.leaseUntil());
    return claim;
  }

  public static ClaimedWork claimThreadWork(
      InMemoryBuiltinHarnessStore store, Long threadId, Duration leaseDuration) {
    return store.transaction(
        tx -> {
          ClaimedWork claim =
              tx.work()
                  .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), leaseDuration, null)
                  .orElseThrow();
          assertEquals(new WorkTarget(WorkTargetType.THREAD, threadId), claim.target());
          return claim;
        });
  }

  // -----------------------------------------------------------------------------------------------
  // transitions / reads（状态转换 / 读取）
  // -----------------------------------------------------------------------------------------------

  static void transitionModel(
      InMemoryBuiltinHarnessStore store,
      Long modelId,
      Function<ModelInvocation, ModelInvocation> f) {
    store.transaction(
        tx -> {
          ModelInvocation model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(f.apply(model));
          return null;
        });
  }

  static void transitionTool(
      InMemoryBuiltinHarnessStore store, Long toolId, Function<ToolInvocation, ToolInvocation> f) {
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          tx.tools().update(List.of(f.apply(tool)));
          return null;
        });
  }

  /** 把 READY ToolInvocation 逐级推进到 SUCCEEDED（用于 mapper 回滚类测试）。 */
  static void succeedToolWith(InMemoryBuiltinHarnessStore store, Long toolId, ToolResult result) {
    transitionTool(store, toolId, t -> t.markApprovalNotRequired(NOW));
    transitionTool(store, toolId, t -> t.markRunning(NOW));
    transitionTool(store, toolId, t -> t.succeed(result, NOW));
  }

  static ThreadState thread(InMemoryBuiltinHarnessStore store, Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId)).orElseThrow();
  }

  public static EntryPath path(InMemoryBuiltinHarnessStore store, Long threadId) {
    return store.transaction(
        tx -> tx.entries().loadPath(tx.threads().find(threadId).orElseThrow().headEntryId()));
  }

  static Entry entry(InMemoryBuiltinHarnessStore store, Long entryId) {
    return store.transaction(tx -> tx.entries().find(entryId)).orElseThrow();
  }

  public static ModelInvocation model(InMemoryBuiltinHarnessStore store, Long modelId) {
    return store.transaction(tx -> builtin(store, tx).findModelInvocation(modelId)).orElseThrow();
  }

  static ToolInvocation tool(InMemoryBuiltinHarnessStore store, Long toolId) {
    return store.transaction(tx -> tx.tools().find(toolId)).orElseThrow();
  }

  static List<ToolInvocation> toolsByAssistant(
      InMemoryBuiltinHarnessStore store, Long assistantEntryId) {
    return store.transaction(tx -> tx.tools().loadByAssistantEntry(assistantEntryId));
  }

  static ThreadCommand command(
      InMemoryBuiltinHarnessStore store, Long threadId, UUID idempotencyKey) {
    return store
        .transaction(tx -> tx.commands().findByIdempotencyKey(threadId, idempotencyKey))
        .orElseThrow();
  }

  static Work work(InMemoryBuiltinHarnessStore store, WorkTarget target) {
    return store.transaction(tx -> tx.work().find(target)).orElse(null);
  }

  // -----------------------------------------------------------------------------------------------
  // payload builders（payload 构造器）
  // -----------------------------------------------------------------------------------------------

  static ModelSelection builtinExecutionModel() {
    return ModelSelection.model(TEST_MODEL_ID, "v1");
  }

  static ModelSelection builtinExecution(BranchSettings settings) {
    if (settings.execution() == null) {
      return builtinExecutionModel();
    }
    BuiltinExecution.Selection selection = BuiltinExecution.parse(settings.execution());
    return ModelSelection.model(selection.modelId(), selection.variant());
  }

  static final Long TEST_MODEL_ID = id(102);
  static final Long TEST_OWNER_ID = id(42);
  static final Long TEST_AGENT_ID = id(43690);

  static BranchSettings branchSettings() {
    return new BranchSettings(TEST_AGENT_ID, BuiltinExecution.of(TEST_MODEL_ID, "v1"));
  }

  /** Resolver 成功后的 INPUT TurnStart：owner 为创建 Thread，contextWindow 已冻结。 */
  static TurnStartPayload resolvedInputTurnStart(Long ownerThreadId) {
    return resolvedInputTurnStart(ownerThreadId, List.of());
  }

  static TurnStartPayload resolvedInputTurnStart(
      Long ownerThreadId, List<ToolBinding> toolBindings) {
    return new TurnStartPayload(TurnStartReason.INPUT, branchSettings(), ownerThreadId, null);
  }

  /** Resolver 成功后的 COMPACTION TurnStart：owner 为创建 Thread，contextWindow 已冻结。 */
  static CompactionStartPayload resolvedCompactionTurnStart(
      Long ownerThreadId, CompactionStart compaction) {
    return new CompactionStartPayload(compaction, branchSettings(), ownerThreadId, null);
  }

  static EntryPayload userMessagePayload(String text) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))), null, null);
  }

  /** ASSISTANT MESSAGE payload；{@code callIds} 按 callIndex 生成 bash tool call。 */
  static EntryPayload assistantPayload(List<String> callIds) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (int i = 0; i < callIds.size(); i++) {
      contents.add(new ToolCallMessageContent(callIds.get(i), "bash", "bash", "{}"));
    }
    contents.add(new TextMessageContent("assistant reply"));
    GenerationStopReason stopReason =
        callIds.isEmpty() ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE;
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, contents),
        assistantMetadata(stopReason),
        null);
  }

  /** 真实 ToolResult MESSAGE payload（非 synthetic，status SUCCEEDED），携带产生它的 invocation id。 */
  static EntryPayload realToolResultPayload(
      Long toolInvocationId, Long assistantEntryId, int callIndex, String callId) {
    ToolResultMessageContent content =
        new ToolResultMessageContent(
            callId, "bash", "bash", List.of(new TextMessageContent("ok")), false, "{}");
    ToolResultMetadata metadata =
        new ToolResultMetadata(
            toolInvocationId, assistantEntryId, callIndex, ToolResultStatus.SUCCEEDED, null, null);
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.TOOL, List.of(content)), null, metadata);
  }

  static ToolBinding environmentBinding(String name) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            name,
            "description of " + name,
            name,
            new InputSchema("arguments", Map.of(), Set.of(), true),
            ToolSideEffect.IDEMPOTENT,
            Duration.ofSeconds(30));
    return new ToolBinding(
        new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
        EnvironmentSupport.ROUTED,
        ENV_ID,
        "dev",
        (ENV_ID) == null ? null : "/workspace");
  }

  static ModelRequestSpec tooledRequest(List<String> toolNames) {
    List<ToolBinding> bindings = new ArrayList<>();
    for (String name : toolNames) {
      bindings.add(hostBinding(name));
    }
    return requestWithBindings(bindings);
  }

  public static ModelRequestSpec plainRequest() {
    return tooledRequest(List.of());
  }

  static ModelRequestSpec requestWithBindings(List<ToolBinding> bindings) {
    return spec(
        ProviderType.OPENAI,
        modelDescriptor(TEST_MODEL_ID),
        new ModelVariant("v1", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        bindings,
        List.of());
  }

  /** 按 candidate BranchSettings 构造机械一致的 Resolved spec（model / variant）。 */
  static ModelRequestSpec requestFor(BranchSettings settings) {
    return requestFor(settings, TEST_OWNER_ID);
  }

  static ModelRequestSpec requestFor(EntryPath path) {
    Long owner =
        path.openTurnStart()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .map(TurnStartPayload::identity)
            .filter(Objects::nonNull)
            .map(identity -> identity.agent().ownerId())
            .orElse(TEST_OWNER_ID);
    return requestFor(path.baseSettings(), owner);
  }

  private static ModelRequestSpec requestFor(BranchSettings settings, Long owner) {
    ModelSelection execution = builtinExecution(settings);
    Long modelRef = execution.modelRef();
    return spec(
        ProviderType.OPENAI,
        modelDescriptor(modelRef),
        new ModelVariant(execution.variant(), null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of());
  }

  static ToolInvocationRequest toolRequest(String callId) {
    return new ToolInvocationRequest(new ToolCall(callId, "bash", "{}"), hostBinding("bash"));
  }

  /** 按指定模型构造机械一致的压缩 Resolved 请求（零 bindings）。 */
  static ModelRequestSpec compactionRequest(ModelSelection model) {
    return spec(
        ProviderType.OPENAI,
        modelDescriptor(model.modelRef()),
        new ModelVariant(model.variant(), null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of());
  }

  static ModelRequestSpec compactionRequest(CompactionPreparation preparation) {
    return compactionRequest(ModelSelection.model(id(214), "v1"));
  }

  /**
   * 种子一条压缩可触发状态（closed-turn Entry-only）：关闭的两段 INPUT turn 历史 + Thread head。历史事实仅由 immutable Entry
   * 构成：TURN_START 的 owner/contextWindow 决定 turn 归属，turn2 ASSISTANT metadata 携带 caller 指定的 {@code
   * usage}（planner 依赖它）；不 seed/保留任何 ModelInvocation（closed turn 不保留 invocation）。
   */
  static ClosedTurnBaseline seedCompactionReadyClosedTurn(
      InMemoryBuiltinHarnessStore store, ModelUsage usage) {
    return seedCompactionReadyClosedTurn(store, usage, false);
  }

  static ClosedTurnBaseline seedCompactionReadyClosedTurn(
      InMemoryBuiltinHarnessStore store, ModelUsage usage, boolean continueModel) {
    // Two admitted INPUT identities carry the frozen facts; only historical assistant outcomes are
    // structural seeds.
    Baseline baseline = seedBaseline(store);
    String firstText = "historical user " + "h".repeat(50_000);
    AcceptedTestInput firstAccepted = submitTestInput(store, baseline.threadId(), firstText);
    OpenTurnBaseline first =
        materializeAcceptedInput(
            store,
            baseline,
            firstAccepted,
            firstText,
            threadId -> resolvedInputTurnStart(threadId));
    store.transaction(
        tx -> {
          tx.sessions().lockForKeyShare(baseline.sessionId()).orElseThrow();
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          Long assistantId = tx.nextId();
          Long endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      baseline.sessionId(),
                      first.userEntryId(),
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new TextMessageContent(
                                      "historical assistant " + "a".repeat(50_000)))),
                          new AssistantMessageMetadata(GenerationStopReason.COMPLETE, usage()),
                          null),
                      NOW));
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      baseline.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          first.turnStartEntryId(), TurnEndOutcome.COMPLETED, false, null),
                      NOW));
          tx.threads()
              .update(
                  thread.advanceHeadAndInputThroughSequence(
                      endId, thread.inputThroughSequence(), NOW));
          return endId;
        });

    String secondText = compactionUserText();
    AcceptedTestInput secondAccepted = submitTestInput(store, baseline.threadId(), secondText);
    OpenTurnBaseline second =
        materializeAcceptedInput(
            store,
            baseline,
            secondAccepted,
            secondText,
            threadId -> resolvedInputTurnStart(threadId));
    ProviderResponse response = successResponse(usage, cost(), "assistant reply");
    return store.transaction(
        tx -> {
          tx.sessions().lockForKeyShare(baseline.sessionId()).orElseThrow();
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          Long assistantId = tx.nextId();
          Long endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      baseline.sessionId(),
                      second.userEntryId(),
                      new BuiltinHistoryPayloadMapper()
                          .assistantPayload(response, List.of(), null, null, null),
                      NOW));
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      baseline.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          second.turnStartEntryId(), TurnEndOutcome.COMPLETED, continueModel, null),
                      NOW));
          tx.threads()
              .update(
                  thread.advanceHeadAndInputThroughSequence(
                      endId, thread.inputThroughSequence(), NOW));
          return new ClosedTurnBaseline(
              baseline.sessionId(),
              baseline.rootEntryId(),
              second.turnStartEntryId(),
              second.userEntryId(),
              assistantId,
              endId,
              baseline.threadId());
        });
  }

  /** 长 USER 文本：估计 token（22_500）超过默认 keepRecentTokens（20_000），保证 planner 把 cut 选在 turn2 USER 上。 */
  static String compactionUserText() {
    return "user asks a very long question" + "x".repeat(90_000);
  }

  /** SUCCEEDED response：{@code callIds} 个 tool call（name 均为 {@code toolName}）。 */
  static ProviderResponse successResponse(List<String> callIds, String toolName) {
    List<ProviderToolCall> calls = new ArrayList<>();
    for (String callId : callIds) {
      calls.add(new ProviderToolCall(callId, toolName, "{}"));
    }
    GenerationStopReason stopReason =
        callIds.isEmpty() ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE;
    return new ProviderResponse("response text", "", calls, stopReason, usage(), "req-1", null);
  }

  static ProviderResponse successResponse(List<ProviderToolCall> calls) {
    return new ProviderResponse(
        "response text", "", calls, GenerationStopReason.COMPLETE, usage(), "req-1", null);
  }

  /** 显式 stop reason 的 SUCCEEDED response（覆盖 LENGTH / FILTERED 等矩阵路径）。 */
  static ProviderResponse successResponse(
      String text, List<ProviderToolCall> calls, GenerationStopReason stopReason) {
    return new ProviderResponse(text, "", calls, stopReason, usage(), "req-1", null);
  }

  /**
   * 带显式 usage/cost 的 SUCCEEDED response：文本即 assistant 文本、metadata 随 response 快照（live attach 需全等）。
   */
  static ProviderResponse successResponse(ModelUsage usage, ModelCost cost, String text) {
    return new ProviderResponse(
        text, "", List.of(), GenerationStopReason.COMPLETE, usage, "req-1", null);
  }

  static ToolResult successToolResult(String callId) {
    return new ToolResult(callId, List.of(new TextResultContent("tool ok")), false, "{}");
  }

  static AssistantMessageMetadata assistantMetadata(GenerationStopReason stopReason) {
    return new AssistantMessageMetadata(stopReason, usage());
  }

  private static ModelUsage usage() {
    return new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L);
  }

  private static ModelCost cost() {
    return new ModelCost(
        "USD",
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        BigDecimal.ZERO);
  }

  private static ModelDescriptor modelDescriptor() {
    return modelDescriptor(TEST_MODEL_ID);
  }

  private static ModelDescriptor modelDescriptor(Long modelRef) {
    return new ModelDescriptor(
        id(301),
        modelRef,
        modelRef.toString(),
        Set.of(ModelInputModality.TEXT),
        true,
        true,
        false,
        false);
  }

  private static ToolBinding hostBinding(String name) {
    return new ToolBinding(toolDefinition(name), EnvironmentSupport.NONE, null, null, null);
  }

  /** 构造带自定义输入 schema 的 host binding，用于验证 terminal Model apply 的参数边界。 */
  static ToolBinding hostBindingWithSchema(String name, InputSchema inputSchema) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            name,
            "description of " + name,
            name,
            inputSchema,
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(30));
    AgentToolDefinition definition = new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE);
    return new ToolBinding(definition, EnvironmentSupport.NONE, null, null, null);
  }

  private static ToolDescriptor toolDescriptor(String name) {
    return new ToolDescriptor(
        name,
        "description of " + name,
        name,
        new InputSchema("arguments", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(30));
  }

  private static AgentToolDefinition toolDefinition(String name) {
    return new AgentToolDefinition(toolDescriptor(name), ToolVisibility.SELECTABLE);
  }

  // -----------------------------------------------------------------------------------------------
  // fakes（测试替身）
  // -----------------------------------------------------------------------------------------------

  /** Scripted fake resolver：队列结果 / 固定异常 / resolve 前 hook；记录最近一次入参。 */
  static final class FakeTurnResolver implements TurnResolver {
    final Deque<Result> results = new ArrayDeque<>();
    RuntimeException failure;
    Runnable onResolve;
    boolean autoConsistent;
    Long lastThreadId;
    EntryPath lastPath;
    CompactionPreparation lastPreparation;
    int calls;

    @Override
    public OptionalInt contextWindow(
        TurnIdentity.AgentRef agent, ExecutionSelection executionOverride) {
      return OptionalInt.of(CONTEXT_WINDOW);
    }

    @Override
    public Result resolve(
        Long threadId, Long rootSessionId, EntryPath path, String preparationJson) {
      lastPreparation = null;
      calls++;
      lastThreadId = threadId;
      lastPath = path;
      if (onResolve != null) {
        onResolve.run();
      }
      if (failure != null) {
        throw failure;
      }
      if (autoConsistent) {
        return new TurnResolver.Resolved(requestFor(path));
      }
      if (results.isEmpty()) {
        return null;
      }
      return results.poll();
    }

    @Override
    public Result resolveCompaction(EntryPath path) {
      var compaction =
          ((CompactionStartPayload) path.openCompactionStart().orElseThrow().payload())
              .compaction();
      lastPreparation = new CompactionPreparation(compaction.trigger(), compaction.cutEntryId());
      calls++;
      lastThreadId = path.root().sessionId();
      lastPath = path;
      if (onResolve != null) {
        onResolve.run();
      }
      if (failure != null) {
        throw failure;
      }
      if (autoConsistent || results.isEmpty()) {
        return new TurnResolver.CompactionResolved(4096);
      }
      return results.poll();
    }
  }

  static final class MutableClock extends Clock {
    private volatile Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  /** 每次测试一个 Fixture：InMemory store + fake resolver + 可变时钟 + ThreadProcessor + HarnessRuntime。 */
  public static final class Fixture {
    public final MutableClock clock = new MutableClock(NOW);
    public final InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();

    {
      store.setClock(clock);
    }

    public final FakeTurnResolver resolver = new FakeTurnResolver();
    public final ThreadProcessor processor;
    public final HarnessRuntime runtime;
    public ClaimedWork claim;

    public Fixture() {
      this((HarnessStore) null);
    }

    /** {@code processorStore} 非空时 processor 使用包装 store（seed/断言仍用 {@link #store}）。 */
    Fixture(HarnessStore processorStore) {
      this(processorStore, COMPACTION_CONFIG);
    }

    Fixture(CompactionConfig compactionConfig) {
      this(null, compactionConfig);
    }

    private Fixture(HarnessStore processorStore, CompactionConfig compactionConfig) {
      HarnessStore targetStore = processorStore == null ? store : processorStore;
      CompactionConfigProvider configProvider = () -> compactionConfig;
      BuiltinAgentDriver driver = HarnessRuntimeTestSupport.driver(store, resolver);
      DriverRegistry registry = new DriverRegistry(List.of(driver));
      this.runtime = new HarnessRuntime(targetStore, registry, configProvider);
      this.processor =
          new ThreadProcessor(
              targetStore,
              registry,
              new ThreadProcessorConfig(() -> RESOLVE_FAILURE_DELAY, configProvider));
    }

    /** 认领下一条 THREAD Work，核对目标线程后处理一次（single-action）。 */
    public ThreadProcessResult nextClaim(Long threadId) {
      return processor.process(claimThreadWork(store, threadId));
    }
  }

  /**
   * 包装 InMemory store 的 test fake：第 {@code loseAtFenceCall} 次 {@code lockClaimedWork} 调用开始返回 empty
   * （模拟 claim 在最终 fence 处丢失）。用于证明 final fence 丢失时整事务回滚、零 durable mutation。
   */
  static HarnessStore claimLosingStore(InMemoryBuiltinHarnessStore real, int loseAtFenceCall) {
    AtomicInteger fenceCalls = new AtomicInteger();
    InvocationHandler storeHandler =
        (storeProxy, method, args) -> {
          if (method.getName().equals("transaction")) {
            @SuppressWarnings("unchecked")
            Function<HarnessStore.Transaction, ?> callback =
                (Function<HarnessStore.Transaction, ?>) args[0];
            return real.transaction(
                tx -> {
                  HarnessStore.Transaction wrapped =
                      wrap(
                          tx,
                          (call, next) -> {
                            if (call.operation().equals("work.lockClaimed")
                                && fenceCalls.incrementAndGet() >= loseAtFenceCall) {
                              return Optional.empty();
                            }
                            return next.invoke();
                          });
                  return callback.apply(wrapped);
                });
          }
          return method.invoke(real, args);
        };
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(), new Class<?>[] {HarnessStore.class}, storeHandler);
  }
}
