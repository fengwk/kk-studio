package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreCallProbe.wrap;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.ObjectSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * HarnessRuntime 控制面测试用的包内 fixture 构建器：基于 {@link InMemoryBuiltinHarnessStore} 提供原子的
 * Session/Entry/Thread/Invocation/Work 种子，以及小型 value 构建器。
 */
public final class HarnessRuntimeTestSupport {

  static final TurnResolver UNUSED_RESOLVER =
      new TurnResolver() {
        @Override
        public OptionalInt contextWindow(
            TurnIdentity.AgentRef agent, ExecutionSelection executionOverride) {
          return OptionalInt.of(100_000);
        }

        @Override
        public Result resolve(
            UUID threadId,
            UUID rootSessionId,
            EntryPath path,
            CompactionPreparation preparation,
            String preparationJson) {
          return null;
        }
      };
  static final CompactionConfigProvider DEFAULT_COMPACTION_PROVIDER =
      () -> new CompactionConfig(20_000);

  static final UUID OWNER_THREAD_ID = new UUID(0L, 1L);
  static final Instant T0 = Instant.ofEpochMilli(1_000);
  static final Instant T1 = Instant.ofEpochMilli(2_000);
  static final Instant T2 = Instant.ofEpochMilli(3_000);
  static final Instant T3 = Instant.ofEpochMilli(4_000);
  static final Instant T5 = Instant.ofEpochMilli(6_000);
  static final Instant T6 = Instant.ofEpochMilli(7_000);

  /** 测试种子用的合法 64 位小写 SHA-256 creation request hash（非 NEW_SESSION/ENTRY 路径的任意固定值）。 */
  static final String CREATION_REQUEST_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  static final EnvironmentId ENV = EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  static final EnvironmentId ENV2 = EnvironmentId.parse("22222222-2222-2222-2222-222222222222");

  private HarnessRuntimeTestSupport() {}

  /** 创建仅带默认/未使用依赖的测试 Runtime 控制面。 */
  static HarnessRuntime runtime(HarnessStore store, Clock clock) {
    useClock(store, clock);
    return new HarnessRuntime(
        store,
        new DriverRegistry(List.of(driver(store, UNUSED_RESOLVER))),
        DEFAULT_COMPACTION_PROVIDER);
  }

  /** 创建带指定 resolver 与 compaction provider 的测试 Runtime。 */
  static HarnessRuntime runtime(
      HarnessStore store,
      Clock clock,
      TurnResolver resolver,
      CompactionConfigProvider compactionConfigProvider) {
    useClock(store, clock);
    return new HarnessRuntime(
        store, new DriverRegistry(List.of(driver(store, resolver))), compactionConfigProvider);
  }

  /** 创建带 local execution canceller 的测试 Runtime。 */
  static HarnessRuntime runtime(
      HarnessStore store,
      Clock clock,
      Consumer<UUID> modelCanceller,
      Consumer<UUID> toolCanceller) {
    useClock(store, clock);
    return new HarnessRuntime(
        store,
        new DriverRegistry(List.of(driver(store, UNUSED_RESOLVER))),
        DEFAULT_COMPACTION_PROVIDER,
        modelCanceller,
        toolCanceller,
        ignored -> {});
  }

  public static BuiltinAgentDriver driver(HarnessStore store, TurnResolver resolver) {
    Objects.requireNonNull(store, "store");
    return new BuiltinAgentDriver(resolver, mock(ModelProcessor.class));
  }

  /** 测试时钟驱动内存 store 的事务时间（生产实现取数据库时钟）。 */
  static void useClock(HarnessStore store, Clock clock) {
    if (store instanceof InMemoryBuiltinHarnessStore memory) {
      memory.setClock(clock);
    }
  }

  /** 固定 UTC 的测试时钟，可推进 instant 用于 replay/竞态测试。 */
  static final class TestClock extends Clock {
    private Instant instant;

    TestClock(Instant instant) {
      this.instant = instant;
    }

    void advance(Instant value) {
      this.instant = value;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }

  record Baseline(UUID sessionId, UUID rootEntryId, UUID threadId) {}

  record TurnBaseline(UUID sessionId, UUID rootEntryId, UUID turnStartEntryId, UUID threadId) {}

  record ModelBaseline(
      UUID sessionId, UUID rootEntryId, UUID turnStartEntryId, UUID threadId, UUID modelId) {}

  record ToolBaseline(
      UUID sessionId,
      UUID rootEntryId,
      UUID turnStartEntryId,
      UUID threadId,
      UUID assistantEntryId,
      UUID modelId,
      UUID toolId) {}

  record MultiToolBaseline(
      UUID sessionId,
      UUID rootEntryId,
      UUID turnStartEntryId,
      UUID threadId,
      UUID assistantEntryId,
      UUID modelId,
      List<UUID> toolIds) {}

  record ModelFreeMultiToolBaseline(
      UUID sessionId,
      UUID rootEntryId,
      UUID turnStartEntryId,
      UUID threadId,
      UUID assistantEntryId,
      List<UUID> toolIds,
      UUID modelId) {}

  record ContinuationBaseline(
      UUID sessionId, UUID rootEntryId, UUID turnEndEntryId, UUID threadId) {}

  /** Session + ROOT + Thread(head 指向 ROOT)；静默的 IDLE_OR_HISTORICAL baseline。 */
  static Baseline seedBaseline(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.threads().insert(thread(threadId, sessionId, rootEntryId));
          return new Baseline(sessionId, rootEntryId, threadId);
        });
  }

  /** Session + ROOT + 打开的 TURN_START(INPUT) + Thread(head 指向 TURN_START)。 */
  static TurnBaseline seedOpenTurn(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          tx.threads().insert(thread(threadId, sessionId, turnStartEntryId));
          return new TurnBaseline(sessionId, rootEntryId, turnStartEntryId, threadId);
        });
  }

  /** GENERATION_ACTIVE baseline：打开的 turn，在 TURN_START requestHead 上挂一个 RUNNING 的 Model。 */
  static ModelBaseline seedRunningModel(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          tx.threads().insert(thread(threadId, sessionId, turnStartEntryId));
          UUID modelId = tx.nextId();
          ModelInvocation model =
              modelInvocation(modelId, threadId, turnStartEntryId, turnStartEntryId, T1);
          builtin(store, tx).insertModelInvocation(model);
          builtin(store, tx).updateModelInvocation(model.markRunning(T2));
          return new ModelBaseline(sessionId, rootEntryId, turnStartEntryId, threadId, modelId);
        });
  }

  /**
   * GENERATION_ACTIVE baseline，按指定的活动状态（READY / RUNNING）： ROOT -&gt; TURN_START(INPUT) -&gt;
   * USER，thread head 指向 USER entry，model requestHead = USER entry。
   */
  static ModelBaseline seedModel(InMemoryBuiltinHarnessStore store, ModelInvocationStatus status) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          UUID userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          ThreadState thread = thread(threadId, sessionId, userEntryId);
          tx.threads().insert(thread);
          UUID modelId = tx.nextId();
          ModelInvocation model =
              modelInvocation(modelId, threadId, turnStartEntryId, userEntryId, T1);
          builtin(store, tx).insertModelInvocation(model);
          if (status == ModelInvocationStatus.RUNNING) {
            builtin(store, tx).updateModelInvocation(model.markRunning(T2));
          }
          return new ModelBaseline(sessionId, rootEntryId, turnStartEntryId, threadId, modelId);
        });
  }

  /**
   * CONTINUATION turn 上的 GENERATION_ACTIVE：裸的 TURN_START(CONTINUATION) head（真实 plan 形态 没有 input
   * entry），并在该 TURN_START requestHead 上挂一个 RUNNING 的 Model。
   */
  static ModelBaseline seedRunningContinuationModel(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(
                  new Entry(
                      turnStartEntryId,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(
                          TurnStartReason.CONTINUATION,
                          settings(),
                          threadId,
                          null,
                          TurnControlCommands.identity(
                              turnStartEntryId, threadId, rootEntryId, settings())),
                      T1));
          ThreadState thread = thread(threadId, sessionId, turnStartEntryId);
          tx.threads().insert(thread);
          UUID modelId = tx.nextId();
          ModelInvocation model =
              modelInvocation(modelId, threadId, turnStartEntryId, turnStartEntryId, T1);
          builtin(store, tx).insertModelInvocation(model);
          builtin(store, tx).updateModelInvocation(model.markRunning(T2));
          return new ModelBaseline(sessionId, rootEntryId, turnStartEntryId, threadId, modelId);
        });
  }

  /** MODEL_TERMINAL_PENDING baseline：打开的 turn，挂一个尚未 apply 的 terminal Model。 */
  static ModelBaseline seedTerminalModel(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          tx.threads().insert(thread(threadId, sessionId, turnStartEntryId));
          UUID modelId = tx.nextId();
          ModelInvocation model =
              modelInvocation(modelId, threadId, turnStartEntryId, turnStartEntryId, T1);
          builtin(store, tx).insertModelInvocation(model);
          builtin(store, tx).updateModelInvocation(model.cancel(modelError(), T2));
          return new ModelBaseline(sessionId, rootEntryId, turnStartEntryId, threadId, modelId);
        });
  }

  /**
   * 完整 TOOL baseline：ROOT -&gt; TURN_START(INPUT) -&gt; USER -&gt; ASSISTANT(call-1)， 在 assistant
   * 上挂一个 SUCCEEDED 的 Model 与一个 READY 的 ToolInvocation， thread head 指向 assistant entry。
   */
  static ToolBaseline seedToolBaseline(InMemoryBuiltinHarnessStore store) {
    MultiToolBaseline multi = seedToolBaseline(store, 1);
    return new ToolBaseline(
        multi.sessionId(),
        multi.rootEntryId(),
        multi.turnStartEntryId(),
        multi.threadId(),
        multi.assistantEntryId(),
        multi.modelId(),
        multi.toolIds().get(0));
  }

  /**
   * 多 sibling 的 TOOL baseline：assistant 上携带 {@code toolCount} 个 tool call（"call-0" …）， 每个 call 对应一个
   * READY invocation，因此 Stop 可以在一条路径上收敛完整的 sibling 状态矩阵。
   */
  static MultiToolBaseline seedToolBaseline(InMemoryBuiltinHarnessStore store, int toolCount) {
    if (toolCount <= 0) {
      throw new IllegalArgumentException("toolCount must be positive");
    }
    String[] callIds = new String[toolCount];
    for (int i = 0; i < toolCount; i++) {
      callIds[i] = toolCount == 1 ? "call-1" : "call-" + i;
    }
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          ThreadState thread = thread(threadId, sessionId, turnStartEntryId);
          tx.threads().insert(thread);
          UUID userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          ModelRequestSpec requestSpec = tooledModelRequest(List.of("bash"));
          ProviderResponse response = responseWithToolCalls(callIds);
          UUID assistantEntryId = tx.nextId();
          // live attached fixture：assistant Entry 由同一 frozen request + ProviderResponse 经 mapper
          // 生成，
          // 与 validateAttached 的完整 payload 校验保持一致。
          tx.entries()
              .insert(
                  mappedAssistantEntry(
                      assistantEntryId, sessionId, userEntryId, T1, requestSpec, response));
          UUID modelId = tx.nextId();
          ModelInvocation model =
              modelInvocationWithRequest(
                  modelId, threadId, turnStartEntryId, turnStartEntryId, requestSpec, T1);
          builtin(store, tx).insertModelInvocation(model);
          ModelInvocation succeeded = model.markRunning(T2).succeed(response, null, T2);
          builtin(store, tx).updateModelInvocation(model.markRunning(T2));
          builtin(store, tx).updateModelInvocation(succeeded);
          builtin(store, tx)
              .updateModelInvocation(succeeded.attachResultEntry(assistantEntryId, T2));
          List<ToolInvocation> invocations = new ArrayList<>(toolCount);
          List<UUID> toolIds = new ArrayList<>(toolCount);
          for (int callIndex = 0; callIndex < toolCount; callIndex++) {
            UUID toolId = tx.nextId();
            toolIds.add(toolId);
            invocations.add(
                toolInvocation(
                    toolId,
                    threadId,
                    turnStartEntryId,
                    assistantEntryId,
                    callIndex,
                    callIds[callIndex],
                    T1));
          }
          tx.tools().insert(invocations);
          tx.threads().update(thread.advanceHead(assistantEntryId, T2));
          return new MultiToolBaseline(
              sessionId,
              rootEntryId,
              turnStartEntryId,
              threadId,
              assistantEntryId,
              modelId,
              List.copyOf(toolIds));
        });
  }

  /**
   * 无 Model 父行的 TOOL baseline：ROOT -&gt; TURN_START(INPUT, frozen bash binding) -&gt; USER -&gt;
   * ASSISTANT(call-1)，挂一个 READY ToolInvocation，thread head 指向 assistant entry。
   *
   * <p>用于验证合法 Assistant 工具批次在没有任何 ModelInvocation 时仍可审批、执行与 Stop；Tool 的路径归属完全由
   * Thread/TurnStart/Assistant 决定。
   */
  static ToolBaseline seedModelFreeToolBaseline(InMemoryBuiltinHarnessStore store) {
    ModelFreeMultiToolBaseline multi = seedModelFreeToolBaseline(store, 1);
    return new ToolBaseline(
        multi.sessionId(),
        multi.rootEntryId(),
        multi.turnStartEntryId(),
        multi.threadId(),
        multi.assistantEntryId(),
        null,
        multi.toolIds().get(0));
  }

  /** 无 Model 父行的完整多工具批次，调用顺序与 sibling 序号一致。 */
  static ModelFreeMultiToolBaseline seedModelFreeToolBaseline(
      InMemoryBuiltinHarnessStore store, int toolCount) {
    return seedModelFreeToolBaseline(store, toolCount, settings());
  }

  static ModelFreeMultiToolBaseline seedModelFreeToolBaseline(
      InMemoryBuiltinHarnessStore store, int toolCount, BranchSettings branchSettings) {
    if (toolCount <= 0) {
      throw new IllegalArgumentException("toolCount must be positive");
    }
    String[] callIds = new String[toolCount];
    for (int i = 0; i < toolCount; i++) {
      callIds[i] = toolCount == 1 ? "call-1" : "call-" + i;
    }
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries()
              .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(branchSettings), T0));
          tx.entries()
              .insert(
                  turnStartEntry(
                      turnStartEntryId, sessionId, rootEntryId, T1, threadId, branchSettings));
          ThreadState thread = thread(threadId, sessionId, turnStartEntryId);
          tx.threads().insert(thread);
          UUID userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          ModelRequestSpec requestSpec = tooledModelRequest(List.of("bash"));
          ProviderResponse response = responseWithToolCalls(callIds);
          UUID assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  mappedAssistantEntry(
                      assistantEntryId, sessionId, userEntryId, T1, requestSpec, response));
          UUID modelId = null;
          if (branchSettings.execution() == null
              || BuiltinExecution.DRIVER.equals(branchSettings.execution().driver())) {
            modelId = tx.nextId();
            ModelInvocation model =
                modelInvocationWithRequest(
                    modelId, threadId, turnStartEntryId, turnStartEntryId, requestSpec, T1);
            builtin(store, tx).insertModelInvocation(model);
            ModelInvocation succeeded = model.markRunning(T2).succeed(response, null, T2);
            builtin(store, tx).updateModelInvocation(model.markRunning(T2));
            builtin(store, tx).updateModelInvocation(succeeded);
            builtin(store, tx)
                .updateModelInvocation(succeeded.attachResultEntry(assistantEntryId, T2));
          }
          List<UUID> toolIds = new ArrayList<>(toolCount);
          List<ToolInvocation> invocations = new ArrayList<>(toolCount);
          for (int i = 0; i < toolCount; i++) {
            UUID toolId = tx.nextId();
            toolIds.add(toolId);
            invocations.add(
                toolInvocation(
                    toolId, threadId, turnStartEntryId, assistantEntryId, i, callIds[i], T1));
          }
          tx.tools().insert(invocations);
          tx.threads().update(thread.advanceHead(assistantEntryId, T2));
          return new ModelFreeMultiToolBaseline(
              sessionId,
              rootEntryId,
              turnStartEntryId,
              threadId,
              assistantEntryId,
              List.copyOf(toolIds),
              modelId);
        });
  }

  /** {@code ask_user} 的冻结问卷原文：一问单选 + 一问多选，用于覆盖答案覆盖度与顺序归一化。 */
  static final String ASK_USER_QUESTIONNAIRE =
      "{\"questions\":[{\"question\":\"which"
          + " plan?\",\"options\":[{\"label\":\"fast\"},{\"label\":\"safe\",\"recommended\":true}]},{\"question\":\"which"
          + " tracks?\",\"multiple\":true,\"options\":[{\"label\":\"a\"},{\"label\":\"b\"},{\"label\":\"c\"}]}"
          + "]}";

  /** {@code ask_user} TOOL baseline：默认根 Thread、IDLE 状态与标准冻结问卷。 */
  static ToolBaseline seedAskUserBaseline(InMemoryBuiltinHarnessStore store) {
    return seedAskUserBaseline(
        store, null, ThreadExecutionControl.RUNNABLE, ASK_USER_QUESTIONNAIRE);
  }

  /**
   * {@code ask_user} TOOL baseline：ROOT -&gt; TURN_START(INPUT) -&gt; USER -&gt; ASSISTANT(ask_user
   * call)， 挂一个 SUCCEEDED Model 与 READY ToolInvocation；binding 来自内置 contributor（provenance 是身份判据）。
   *
   * <p>可指定父 Thread、初始生命周期状态与冻结问卷原文，用于两类边界：子树中的子 Thread 等待人工输入（祖先递归状态断言），以及 模型/持久化给出不合规 ask_user
   * 参数导致冻结问卷损坏时的 fail-closed 断言。
   */
  static ToolBaseline seedAskUserBaseline(
      InMemoryBuiltinHarnessStore store,
      UUID parentThreadId,
      ThreadExecutionControl status,
      String argumentsJson) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          ThreadState thread =
              new ThreadState(
                  threadId,
                  sessionId,
                  parentThreadId,
                  turnStartEntryId,
                  CREATION_REQUEST_HASH,
                  "main",
                  parentThreadId == null ? threadId : parentThreadId,
                  null,
                  ThreadKind.SUBAGENT,
                  ThreadConstraints.NONE,
                  status,
                  0L,
                  1,
                  0,
                  T0,
                  T0);
          tx.threads().insert(thread);
          UUID userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          ModelRequestSpec requestSpec = askUserModelRequest();
          ProviderResponse response = responseWithToolCall("call-1", "ask_user", argumentsJson);
          UUID assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  mappedAssistantEntry(
                      assistantEntryId, sessionId, userEntryId, T1, requestSpec, response));
          UUID modelId = tx.nextId();
          ModelInvocation model =
              modelInvocationWithRequest(
                  modelId, threadId, turnStartEntryId, turnStartEntryId, requestSpec, T1);
          builtin(store, tx).insertModelInvocation(model);
          ModelInvocation succeeded = model.markRunning(T2).succeed(response, null, T2);
          builtin(store, tx).updateModelInvocation(model.markRunning(T2));
          builtin(store, tx).updateModelInvocation(succeeded);
          builtin(store, tx)
              .updateModelInvocation(succeeded.attachResultEntry(assistantEntryId, T2));
          UUID toolId = tx.nextId();
          tx.tools()
              .insert(
                  List.of(
                      new ToolInvocation(
                          toolId,
                          threadId,
                          turnStartEntryId,
                          assistantEntryId,
                          0,
                          new ToolCall("call-1", "ask_user", argumentsJson),
                          askUserBinding(),
                          ToolInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          T1,
                          T1)));
          tx.threads().update(thread.advanceHead(assistantEntryId, T2));
          return new ToolBaseline(
              sessionId,
              rootEntryId,
              turnStartEntryId,
              threadId,
              assistantEntryId,
              modelId,
              toolId);
        });
  }

  /** 将 {@code ask_user} 调用冻结为 WAITING_INPUT（ToolProcessor 接受等待后的 durable 形状）。 */
  static ToolInvocation parkForInput(
      InMemoryBuiltinHarnessStore store, ToolBaseline baseline, Instant now) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(baseline.toolId()).orElseThrow();
          ToolInvocation waiting = tool.requestInput(now);
          tx.tools().update(List.of(waiting));
          tx.threads().update(thread.touchVersion(now));
          return waiting;
        });
  }

  /** {@code ask_user} 冻结的 Model 请求：toolBindings 只含内置 {@code ask_user}（问卷由 response 携带）。 */
  static ModelRequestSpec askUserModelRequest() {
    ProviderRequest provider = providerRequest();
    return spec(
        ProviderType.OPENAI,
        provider.model(),
        provider.variant(),
        1024,
        "Test system instruction.",
        List.of(askUserBinding()),
        List.of());
  }

  /** 内置 contributor 贡献的 {@code ask_user}：只有该 provenance 才会被运行时视为人工输入等待。 */
  private static ToolBinding askUserBinding() {
    InputSchema schema =
        new InputSchema(
            "ask user questionnaire",
            Map.of(
                "questions",
                new ArraySchema(
                    "questions",
                    new ObjectSchema(
                        "question",
                        Map.of("question", new StringSchema("question")),
                        Set.of("question"),
                        true))),
            Set.of("questions"),
            false);
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "ask_user",
                "ask the user a questionnaire",
                "ask_user",
                schema,
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        new ContributorBinding("builtin", "ask-user"),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  static ProviderResponse responseWithToolCall(
      String toolCallId, String toolName, String argumentsJson) {
    return new ProviderResponse(
        "",
        "",
        List.of(new ProviderToolCall(toolCallId, toolName, argumentsJson)),
        GenerationStopReason.COMPLETE,
        usage(),
        null,
        null,
        null);
  }

  /** 将 TOOL baseline 上的 ToolInvocation 推进到 WAITING_APPROVAL（TOOL_ACTIVE 上下文）。 */
  static ToolInvocation setWaitingApproval(
      InMemoryBuiltinHarnessStore store, ToolBaseline baseline) {
    return setWaitingApproval(store, baseline.toolId());
  }

  /** 将指定 id 的 ToolInvocation 推进到 WAITING_APPROVAL（多 sibling 的 TOOL_ACTIVE 上下文）。 */
  static ToolInvocation setWaitingApproval(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation waiting = tool.requestApproval("tool approval requested", null, T3);
          tx.tools().update(List.of(waiting));
          return waiting;
        });
  }

  /** 将 ToolInvocation 标记为 terminal 但未应用结果（TOOL_TERMINAL_PENDING）。 */
  static ToolInvocation cancelTool(InMemoryBuiltinHarnessStore store, ToolBaseline baseline) {
    return cancelTool(store, baseline.toolId());
  }

  /** 将指定 id 的 ToolInvocation 标记为 terminal CANCELLED 但未应用结果。 */
  static ToolInvocation cancelTool(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation cancelled = tool.cancel(toolError(), T3);
          tx.tools().update(List.of(cancelled));
          return cancelled;
        });
  }

  /** 将指定 id 的 ToolInvocation 从 READY 经 RUNNING 推进到 terminal UNKNOWN（outcome 尚未物化）。 */
  static ToolInvocation unknownTool(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation preflighted = tool.markApprovalNotRequired(T3);
          tx.tools().update(List.of(preflighted));
          ToolInvocation running = preflighted.markRunning(T3);
          tx.tools().update(List.of(running));
          ToolInvocation unknown = running.unknown(toolError(), T3);
          tx.tools().update(List.of(unknown));
          return unknown;
        });
  }

  /** 将指定 tool 保持 READY 并完成 approval preflight（not-required approval，attempt 保持为 0）。 */
  static ToolInvocation approveTool(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated = tool.markApprovalNotRequired(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 将已完成 approval preflight 的 tool 从 READY 推进到 RUNNING（attempt 推进到 1）。 */
  static ToolInvocation markRunningTool(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated = tool.markRunning(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 在一次可重试尝试后将 RUNNING 转回 READY；已确认的 attempt 保持为正值。 */
  static ToolInvocation retryReadyTool(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated = tool.retryReady(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 将指定 tool 从 RUNNING 推进到 SUCCEEDED 并携带真实 result，但 result 尚未挂载。 */
  static ToolInvocation succeedTool(InMemoryBuiltinHarnessStore store, UUID toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated =
              tool.succeed(
                  new ToolResult(
                      tool.call().id(), List.of(new TextResultContent("real result")), false, "{}"),
                  T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 将 tool approval 标记为不需要（READY 配已决定的 neutral approval）。 */
  static ToolInvocation markApprovalNotRequired(
      InMemoryBuiltinHarnessStore store, ToolBaseline baseline) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(baseline.toolId()).orElseThrow();
          ToolInvocation updated = tool.markApprovalNotRequired(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** ROOT -&gt; TURN_START(INPUT) -&gt; USER -&gt; ASSISTANT -&gt; TURN_END(continueModel=true)。 */
  static ContinuationBaseline seedContinuationChain(
      InMemoryBuiltinHarnessStore store, boolean headAtTurnEnd) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          ThreadState thread =
              thread(threadId, sessionId, headAtTurnEnd ? turnStartEntryId : rootEntryId);
          tx.threads().insert(thread);
          UUID userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          UUID assistantEntryId = tx.nextId();
          tx.entries().insert(assistantEntry(assistantEntryId, sessionId, userEntryId, T1));
          UUID turnEndEntryId = tx.nextId();
          tx.entries()
              .insert(
                  turnEndEntry(
                      turnEndEntryId, sessionId, assistantEntryId, T1, turnStartEntryId, true));
          if (headAtTurnEnd) {
            tx.threads().update(thread.advanceHead(turnEndEntryId, T1));
          }
          return new ContinuationBaseline(sessionId, rootEntryId, turnEndEntryId, threadId);
        });
  }

  /** 另一个 Session，自带 ROOT（跨 Session 所有权校验 fixture）。 */
  static UUID seedForeignRoot(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          return rootEntryId;
        });
  }

  /** 在同一 Session 内增加一条 Thread，指向现有 head Entry；名称须与 Session 内其他根不同。 */
  static UUID seedThreadAt(InMemoryBuiltinHarnessStore store, UUID headEntryId) {
    return store.transaction(
        tx -> {
          UUID id = tx.nextId();
          UUID sessionId = tx.entries().loadPath(headEntryId).root().sessionId();
          tx.threads().insert(thread(id, sessionId, headEntryId, "sibling", false));
          return id;
        });
  }

  /** 在同一 Session 内增加一条启用 YOLO 的 Thread，指向现有 head Entry。 */
  static UUID seedYoloThreadAt(InMemoryBuiltinHarnessStore store, UUID headEntryId) {
    return store.transaction(
        tx -> {
          UUID id = tx.nextId();
          UUID sessionId = tx.entries().loadPath(headEntryId).root().sessionId();
          tx.threads().insert(thread(id, sessionId, headEntryId, true));
          return id;
        });
  }

  /**
   * 只充当归属与递归状态坐标的父 Thread：自带 Session（与子线程的 Session 不同，覆盖祖先链多 Session 锁序）、head 停在 ROOT，
   * 生命周期状态为等待子线程。
   *
   * <p>用于断言人工输入的接受只推进目标 Thread，祖先链的递归投影与 Work 不被改写。
   */
  static UUID seedWaitingChildrenParent(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      null,
                      rootEntryId,
                      CREATION_REQUEST_HASH,
                      "parent",
                      threadId,
                      null,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      T0,
                      T0));
          return threadId;
        });
  }

  /** 在 {@code parentEntryId} 下插入一个 TURN_START 子节点，并返回其 id。 */
  static UUID seedChildTurnStart(
      InMemoryBuiltinHarnessStore store, UUID sessionId, UUID parentEntryId) {
    return store.transaction(
        tx -> {
          UUID id = tx.nextId();
          tx.entries().insert(turnStartEntry(id, sessionId, parentEntryId, T1, OWNER_THREAD_ID));
          return id;
        });
  }

  /**
   * 仅测试用的委托 store：其事务在 Thread 行被锁定的那一刻推进可变 {@code clock}， 因此测试可证明控制面在锁等待后才读取时间戳；使用锁前的 instant 会让行的
   * updatedAt 倒退。
   */
  static HarnessStore storeAdvancingClockOnThreadLock(
      InMemoryBuiltinHarnessStore delegate, TestClock clock, Instant advanceTo) {
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(),
            new Class<?>[] {HarnessStore.class},
            (proxy, method, args) -> {
              if (method.getName().equals("transaction")) {
                @SuppressWarnings("unchecked")
                Function<HarnessStore.Transaction, Object> callback =
                    (Function<HarnessStore.Transaction, Object>) args[0];
                return delegate.transaction(
                    tx -> {
                      HarnessStore.Transaction wrapped =
                          wrap(
                              tx,
                              (call, next) -> {
                                if (call.operation().equals("threads.lock")) {
                                  clock.advance(advanceTo);
                                }
                                return next.invoke();
                              });
                      return callback.apply(wrapped);
                    });
              }
              return method.invoke(delegate, args);
            });
  }

  /** 在 thread 上插入一条 QUEUED command（必须是尚无 command 的全新 thread）。 */
  static void seedQueuedCommand(
      InMemoryBuiltinHarnessStore store,
      UUID threadId,
      long sequence,
      ThreadCommandPayload payload,
      UUID idempotencyKey) {
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          ThreadCommandPayload frozenPayload =
              payload instanceof UserMessageCommandPayload message && message.identity() == null
                  ? new UserMessageCommandPayload(
                      message.message(),
                      TurnControlCommands.identity(
                          idempotencyKey, threadId, thread.headEntryId(), settings()),
                      null,
                      null,
                      null)
                  : payload;
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          threadId,
                          sequence,
                          frozenPayload,
                          idempotencyKey,
                          ThreadCommandPayloadJsonCodec.requestHash(frozenPayload),
                          null,
                          null,
                          null,
                          T1)));
          return null;
        });
  }

  /** 请求一条无 lease 的 THREAD Work 行（Resolver 邮箱的推测式围栏）。 */
  static void seedThreadWork(InMemoryBuiltinHarnessStore store, UUID threadId) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }

  /** 请求一条无 lease 的 MODEL Work 行（在 Model 活跃期间被围栏）。 */
  static void seedModelWork(InMemoryBuiltinHarnessStore store, UUID modelId) {
    store.transaction(
        tx -> {
          ModelInvocation model = builtin(store, tx).findModelInvocation(modelId).orElseThrow();
          tx.threads().lock(model.threadId()).orElseThrow();
          tx.work().request(new WorkTarget(BuiltinWorkType.MODEL, modelId));
          return null;
        });
  }

  /** 为指定 invocation 请求一条无 lease 的 TOOL Work 行。 */
  static void seedToolWork(InMemoryBuiltinHarnessStore store, UUID toolId) {
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().find(toolId).orElseThrow();
          tx.threads().lock(tool.threadId()).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.TOOL, toolId));
          return null;
        });
  }

  /** Claim THREAD Work 行，使其带有 active lease 而存在。 */
  static void seedClaimedThreadWork(InMemoryBuiltinHarnessStore store, UUID threadId) {
    seedThreadWork(store, threadId);
    store.transaction(
        tx -> {
          tx.work()
              .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), Duration.between(T0, T3), null);
          return null;
        });
  }

  static Session session(UUID id) {
    return new Session(id, "session-" + id, T0);
  }

  static Entry rootEntry(UUID id, UUID sessionId) {
    return new Entry(id, sessionId, null, new RootPayload(settings()), T0);
  }

  static Entry turnStartEntry(UUID id, UUID sessionId, UUID parentId, Instant createdAt) {
    return turnStartEntry(id, sessionId, parentId, createdAt, OWNER_THREAD_ID);
  }

  static Entry turnStartEntry(
      UUID id, UUID sessionId, UUID parentId, Instant createdAt, UUID ownerThreadId) {
    return turnStartEntry(id, sessionId, parentId, createdAt, ownerThreadId, settings());
  }

  static Entry turnStartEntry(
      UUID id,
      UUID sessionId,
      UUID parentId,
      Instant createdAt,
      UUID ownerThreadId,
      BranchSettings settings) {
    return new Entry(
        id,
        sessionId,
        parentId,
        TurnStartPayload.execution(
            TurnStartReason.INPUT,
            settings,
            ownerThreadId,
            null,
            TurnControlCommands.identity(id, ownerThreadId, parentId, settings)),
        createdAt);
  }

  // The same trusted inputs are frozen on seeded turns and submitted by manual compaction.
  static CompactThreadCommand.Idle manualCompactionCommand(UUID threadId, UUID headEntryId) {
    UUID actorId = new UUID(1, 1);
    return new CompactThreadCommand.Idle(
        threadId,
        actorId,
        headEntryId,
        new TurnIdentity.AgentRef(new UUID(1, 2), actorId, "builtin"),
        new TurnIdentity.Placement(new UUID(1, 3), new UUID(0L, 998L), "/"),
        new UUID(0L, 999L),
        null);
  }

  static TurnStartPayload resolvedCompactionFixtureInput(
      UUID threadId, UUID parentEntryId, UUID turnId, int contextWindow, int maxOutputTokens) {
    var input = manualCompactionCommand(threadId, parentEntryId);
    return new TurnStartPayload(
        TurnStartReason.INPUT,
        new BranchSettings(input.agent().agentId(), null),
        threadId,
        null,
        new TurnIdentity(
            turnId,
            input.actorId(),
            input.spaceId(),
            input.agent(),
            input.placement(),
            List.of(),
            parentEntryId,
            0));
  }

  static Entry userMessageEntry(UUID id, UUID sessionId, UUID parentId, Instant createdAt) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
            null,
            null),
        createdAt);
  }

  static Entry assistantEntry(
      UUID id, UUID sessionId, UUID parentId, Instant createdAt, String... toolCallIds) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (String toolCallId : toolCallIds) {
      contents.add(new ToolCallMessageContent(toolCallId, "bash", "bash", "{}"));
    }
    contents.add(new TextMessageContent("assistant reply"));
    GenerationStopReason stopReason =
        toolCallIds.length > 0 ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE;
    return new Entry(
        id,
        sessionId,
        parentId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, contents),
            assistantMetadata(stopReason),
            null),
        createdAt);
  }

  static Entry turnEndEntry(
      UUID id,
      UUID sessionId,
      UUID parentId,
      Instant createdAt,
      UUID turnStartEntryId,
      boolean continueModel) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, continueModel, null, null),
        createdAt);
  }

  static ThreadState thread(UUID id, UUID sessionId, UUID headEntryId) {
    return thread(id, sessionId, headEntryId, "main", false);
  }

  static ThreadState thread(UUID id, UUID sessionId, UUID headEntryId, boolean yoloEnabled) {
    return thread(id, sessionId, headEntryId, "main", yoloEnabled);
  }

  static ThreadState thread(
      UUID id, UUID sessionId, UUID headEntryId, String name, boolean yoloEnabled) {
    return new ThreadState(
        id,
        sessionId,
        null,
        headEntryId,
        CREATION_REQUEST_HASH,
        name,
        id,
        yoloEnabled ? id : null,
        ThreadKind.USER,
        ThreadConstraints.NONE,
        ThreadExecutionControl.RUNNABLE,
        0L,
        1,
        0,
        T0,
        T0);
  }

  static ThreadCommand withConsumedTurnStart(ThreadCommand command, UUID turnStartEntryId) {
    return command.markApplied(turnStartEntryId);
  }

  /** 使用给定的稳定 client id 与文本构造一条 USER_MESSAGE command。 */
  static NewThreadCommand userMessageCommand(UUID idempotencyKey, String text) {
    UserMessageCommandPayload payload = userMessagePayload(text);
    return new NewThreadCommand(
        payload, idempotencyKey, ThreadCommandPayloadJsonCodec.requestHash(payload));
  }

  /** 使用给定的稳定 client id 与文本构造一条 USER role 的 CUSTOM_MESSAGE command。 */
  static NewThreadCommand userCustomMessageCommand(UUID idempotencyKey, String text) {
    return new NewThreadCommand(
        new CustomMessageCommandPayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)))),
        idempotencyKey,
        ThreadCommandPayloadJsonCodec.requestHash(
            new CustomMessageCommandPayload(
                new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))))));
  }

  /** 使用给定的稳定 client id 与文本构造一条运行时注入的 USER system-reminder CUSTOM_MESSAGE command。 */
  static NewThreadCommand systemReminderCommand(UUID idempotencyKey, String text) {
    return new NewThreadCommand(
        new CustomMessageCommandPayload(AgentMessage.user(SystemReminder.wrap(text))),
        idempotencyKey,
        ThreadCommandPayloadJsonCodec.requestHash(
            new CustomMessageCommandPayload(AgentMessage.user(SystemReminder.wrap(text)))));
  }

  static UserMessageCommandPayload userMessagePayload(String text) {
    return new UserMessageCommandPayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))));
  }

  static ModelInvocation modelInvocation(
      UUID id, UUID threadId, UUID turnStartEntryId, UUID requestHeadEntryId, Instant createdAt) {
    return new ModelInvocation(
        id,
        threadId,
        turnStartEntryId,
        requestHeadEntryId,
        modelRequest(),
        ModelInvocationStatus.READY,
        0,
        null,
        null,
        null,
        null,
        List.of(),
        createdAt,
        createdAt,
        null,
        null);
  }

  /**
   * READY model invocation with an explicit frozen request（live tool baseline 需要 tooled binding）。
   */
  static ModelInvocation modelInvocationWithRequest(
      UUID id,
      UUID threadId,
      UUID turnStartEntryId,
      UUID requestHeadEntryId,
      ModelRequestSpec requestSpec,
      Instant createdAt) {
    return new ModelInvocation(
        id,
        threadId,
        turnStartEntryId,
        requestHeadEntryId,
        requestSpec,
        ModelInvocationStatus.READY,
        0,
        null,
        null,
        null,
        null,
        List.of(),
        createdAt,
        createdAt,
        null,
        null);
  }

  /** live tool baseline 的 tooled 冻结请求：按 {@code toolNames} 构造 host bindings。 */
  static ModelRequestSpec tooledModelRequest(List<String> toolNames) {
    List<ToolBinding> bindings = new ArrayList<>();
    for (String name : toolNames) {
      bindings.add(
          new ToolBinding(
              toolDefinition(name),
              new ContributorBinding("core", name),
              EnvironmentSupport.NONE,
              null,
              null,
              null));
    }
    return spec(
        ProviderType.OPENAI,
        modelDescriptor(),
        new ModelVariant("v1", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        bindings,
        List.of());
  }

  /**
   * 由同一 frozen request + ProviderResponse 经 BuiltinHistoryPayloadMapper 精确生成 live assistant Entry。
   */
  static Entry mappedAssistantEntry(
      UUID id,
      UUID sessionId,
      UUID parentId,
      Instant createdAt,
      ModelRequestSpec requestSpec,
      ProviderResponse response) {
    return mappedAssistantEntry(id, sessionId, parentId, createdAt, requestSpec, response, T2);
  }

  static Entry mappedAssistantEntry(
      UUID id,
      UUID sessionId,
      UUID parentId,
      Instant createdAt,
      ModelRequestSpec requestSpec,
      ProviderResponse response,
      Instant requestedAt) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new BuiltinHistoryPayloadMapper()
            .assistantPayload(
                response,
                requestSpec.toolBindings(),
                actualSelection(requestSpec),
                requestedAt,
                null),
        createdAt);
  }

  static ToolInvocation toolInvocation(
      UUID id,
      UUID threadId,
      UUID turnStartEntryId,
      UUID assistantEntryId,
      int callIndex,
      String toolCallId,
      Instant createdAt) {
    return new ToolInvocation(
        id,
        threadId,
        turnStartEntryId,
        assistantEntryId,
        callIndex,
        new ToolCall(toolCallId, "bash", "{}"),
        hostBinding(),
        ToolInvocationStatus.READY,
        0,
        null,
        null,
        null,
        createdAt,
        createdAt);
  }

  static ExecutionSelection executionSelection() {
    return BuiltinExecution.of(
        UUID.nameUUIDFromBytes("model".getBytes(StandardCharsets.UTF_8)), "v1");
  }

  static BranchSettings settings() {
    return new BranchSettings(
        UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)), executionSelection());
  }

  static ModelRequestSpec modelRequest() {
    ProviderRequest provider = providerRequest();
    return spec(
        ProviderType.OPENAI,
        provider.model(),
        provider.variant(),
        1024,
        "Test system instruction.",
        List.of(),
        List.of());
  }

  static ProviderResponse responseWithToolCalls(String... toolCallIds) {
    List<ProviderToolCall> calls = new ArrayList<>(toolCallIds.length);
    for (String toolCallId : toolCallIds) {
      calls.add(new ProviderToolCall(toolCallId, "bash", "{}"));
    }
    return new ProviderResponse(
        "", "", calls, GenerationStopReason.COMPLETE, usage(), null, null, null);
  }

  static ModelInvocationError modelError() {
    return new ModelInvocationError(ProviderErrorKind.TRANSIENT, "model boom");
  }

  static ToolInvocationError toolError() {
    return new ToolInvocationError("CANCELLED", "cancelled");
  }

  private static AssistantMessageMetadata assistantMetadata(GenerationStopReason stopReason) {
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

  private static ProviderRequest providerRequest() {
    return new ProviderRequest(
        modelDescriptor(),
        new ModelVariant("v1", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of(),
        ProviderCacheControl.none());
  }

  private static ModelDescriptor modelDescriptor() {
    return new ModelDescriptor(
        "provider", "model", "model", Set.of(ModelInputModality.TEXT), true, true, false, false);
  }

  private static ToolBinding hostBinding() {
    return new ToolBinding(
        toolDefinition("bash"),
        new ContributorBinding("core", "bash"),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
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

  /** 在 in-memory store 上运行 void 事务体的辅助方法。 */
  static void inTransaction(
      InMemoryBuiltinHarnessStore store, Consumer<HarnessStore.Transaction> body) {
    store.transaction(
        tx -> {
          body.accept(tx);
          return null;
        });
  }

  /** Stop 结果为 STOPPED（非 replay，且返回了请求目标自己的持久回执）。 */
  static void assertStopped(StopResult result) {
    assertFalse(result.replayed());
    assertNotNull(targetReceipt(result));
  }

  /** 从 StopResult 取出请求目标自己的回执；缺失视为不变量破损。 */
  static StoppedThreadReceipt targetReceipt(StopResult result) {
    return result.stoppedThreads().stream()
        .filter(receipt -> receipt.threadId().equals(result.thread().id()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("target stop receipt missing"));
  }

  /** Stop 结果为 replay（幂等重放既有 STOPPED 事实）。 */
  static void assertReplayed(StopResult result) {
    assertTrue(result.replayed());
  }

  private static ModelSelection actualSelection(ModelRequestSpec requestSpec) {
    if (requestSpec.groupExecution() == null) {
      return ModelSelection.model(requestSpec.model().modelName(), requestSpec.variant().id());
    }
    var member = requestSpec.groupExecution().members().getFirst();
    return ModelSelection.model(member.model().modelName(), member.variant().id());
  }
}
