package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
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
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * HarnessRuntime 控制面测试用的包内 fixture 构建器：基于 {@link InMemoryHarnessStore} 提供原子的
 * Session/Entry/Thread/Invocation/Work 种子，以及小型 value 构建器。
 */
public final class HarnessRuntimeTestSupport {

  static final CompactionConfigProvider DEFAULT_COMPACTION_PROVIDER =
      () -> new CompactionConfig(20_000);

  static final Long OWNER_THREAD_ID = TestIds.id(1L);
  static final Instant T0 = Instant.ofEpochMilli(1_000);
  static final Instant T1 = Instant.ofEpochMilli(2_000);
  static final Instant T2 = Instant.ofEpochMilli(3_000);
  static final Instant T3 = Instant.ofEpochMilli(4_000);
  static final Instant T5 = Instant.ofEpochMilli(6_000);
  static final Instant T6 = Instant.ofEpochMilli(7_000);

  /** 测试种子用的合法 64 位小写 SHA-256 creation request hash（非 NEW_SESSION/ENTRY 路径的任意固定值）。 */
  public static final String CREATION_REQUEST_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  static final Long AGENT_ID = TestIds.id(900L);
  static final EnvironmentId ENV = EnvironmentId.parse("901");
  static final EnvironmentId ENV2 = EnvironmentId.parse("902");

  private HarnessRuntimeTestSupport() {}

  /** 创建仅带默认/未使用依赖的测试 Runtime 控制面。 */
  static HarnessRuntime runtime(HarnessStore store, Clock clock) {
    useClock(store, clock);
    return new HarnessRuntime(
        store,
        new DriverRegistry(List.of(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin"))),
        DEFAULT_COMPACTION_PROVIDER);
  }

  /** 创建真实 same-session 分支并接纳其首个用户回合。 */
  static TurnReceipt createBranch(
      HarnessRuntime runtime,
      Long sourceThreadId,
      Long turnEndEntryId,
      Long threadId,
      String threadName) {
    return createBranch(
        runtime, sourceThreadId, turnEndEntryId, threadId, threadName, branchOpeningTurn(threadId));
  }

  static TurnReceipt createBranch(
      HarnessRuntime runtime,
      Long sourceThreadId,
      Long turnEndEntryId,
      Long threadId,
      String threadName,
      OpeningTurn firstTurn) {
    return runtime.createExecutionBranch(
        sourceThreadId,
        null,
        turnEndEntryId,
        threadId,
        threadName,
        firstTurn,
        AcceptancePreflight.IDENTITY);
  }

  public static TurnCommand.Start turnStart(
      Long threadId, Long expectedHead, Long actorId, UUID key, String text) {
    TurnIdentity frozen =
        TurnControlCommands.identity(expectedHead, threadId, expectedHead, settings());
    return new TurnCommand.Start(
        threadId,
        actorId,
        key,
        expectedHead,
        null,
        AgentMessage.user(text),
        frozen.agent(),
        frozen.placement(),
        frozen.spaceId());
  }

  public static TurnReceipt submitUserTurn(
      HarnessRuntime runtime,
      Long threadId,
      Long expectedHead,
      Long actorId,
      UUID key,
      String text) {
    return runtime.submitTurn(
        turnStart(threadId, expectedHead, actorId, key, text), AcceptancePreflight.IDENTITY);
  }

  public static TurnReceipt submitUserTurn(
      HarnessRuntime runtime, Long threadId, Long expectedHead, UUID key, String text) {
    return submitUserTurn(runtime, threadId, expectedHead, TestIds.id(700L), key, text);
  }

  static OpeningTurn branchOpeningTurn(Long threadId) {
    return new OpeningTurn(
        threadId,
        TestIds.key(threadId),
        null,
        AgentMessage.user("branch first turn"),
        new TurnIdentity.AgentRef(AGENT_ID, threadId, "fake"),
        new TurnIdentity.Placement(threadId, TestIds.id(998L), "/"),
        TestIds.id(999L),
        null);
  }

  /** 创建带指定 Driver 与 compaction provider 的测试 Runtime。 */
  static HarnessRuntime runtime(
      HarnessStore store,
      Clock clock,
      AgentDriver driver,
      CompactionConfigProvider compactionConfigProvider) {
    useClock(store, clock);
    return new HarnessRuntime(store, new DriverRegistry(List.of(driver)), compactionConfigProvider);
  }

  /** 创建带 local execution canceller 的测试 Runtime。 */
  static HarnessRuntime runtime(
      HarnessStore store,
      Clock clock,
      Consumer<Long> driverCanceller,
      Consumer<Long> toolCanceller) {
    useClock(store, clock);
    return new HarnessRuntime(
        store,
        new DriverRegistry(List.of(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin"))),
        DEFAULT_COMPACTION_PROVIDER,
        driverCanceller,
        toolCanceller,
        ignored -> {});
  }

  /** 测试时钟驱动内存 store 的事务时间（生产实现取数据库时钟）。 */
  static void useClock(HarnessStore store, Clock clock) {
    if (store instanceof InMemoryHarnessStore memory) {
      memory.setClock(clock);
    }
  }

  /** 测试专用：转调执行树收集器的确定性子树 stopRequestId 推导，不扩大生产 API。 */
  public static UUID deriveChildStopRequestId(UUID parentStopRequestId, Long childThreadId) {
    return StopTreeCollector.deriveChildStopRequestId(parentStopRequestId, childThreadId);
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

  public record Baseline(Long sessionId, Long rootEntryId, Long threadId) {}

  record TurnBaseline(Long sessionId, Long rootEntryId, Long turnStartEntryId, Long threadId) {}

  record ToolBaseline(
      Long sessionId,
      Long rootEntryId,
      Long turnStartEntryId,
      Long threadId,
      Long assistantEntryId,
      Long modelId,
      Long toolId) {}

  record MultiToolBaseline(
      Long sessionId,
      Long rootEntryId,
      Long turnStartEntryId,
      Long threadId,
      Long assistantEntryId,
      Long modelId,
      List<Long> toolIds) {}

  record ModelFreeMultiToolBaseline(
      Long sessionId,
      Long rootEntryId,
      Long turnStartEntryId,
      Long threadId,
      Long assistantEntryId,
      List<Long> toolIds) {}

  record ContinuationBaseline(
      Long sessionId, Long rootEntryId, Long turnEndEntryId, Long threadId) {}

  /** Session + ROOT + Thread(head 指向 ROOT)；静默的 IDLE_OR_HISTORICAL baseline。 */
  public static Baseline seedBaseline(InMemoryHarnessStore store) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.threads().insert(thread(threadId, sessionId, rootEntryId));
          return new Baseline(sessionId, rootEntryId, threadId);
        });
  }

  /** Session + ROOT + 打开的 TURN_START(INPUT) + Thread(head 指向 TURN_START)。 */
  static TurnBaseline seedOpenTurn(InMemoryHarnessStore store) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long turnStartEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          tx.threads().insert(thread(threadId, sessionId, turnStartEntryId));
          return new TurnBaseline(sessionId, rootEntryId, turnStartEntryId, threadId);
        });
  }

  /** TOOL baseline：无 Model 父行，assistant 上挂一个 READY bash ToolInvocation。 */
  static ToolBaseline seedToolBaseline(InMemoryHarnessStore store) {
    MultiToolBaseline multi = seedToolBaseline(store, 1);
    return new ToolBaseline(
        multi.sessionId(),
        multi.rootEntryId(),
        multi.turnStartEntryId(),
        multi.threadId(),
        multi.assistantEntryId(),
        null,
        multi.toolIds().get(0));
  }

  /** 多 sibling 的 TOOL baseline：无 Model 父行，assistant 上携带 {@code toolCount} 个 bash tool call。 */
  static MultiToolBaseline seedToolBaseline(InMemoryHarnessStore store, int toolCount) {
    ModelFreeMultiToolBaseline multi = seedModelFreeToolBaseline(store, toolCount);
    return new MultiToolBaseline(
        multi.sessionId(),
        multi.rootEntryId(),
        multi.turnStartEntryId(),
        multi.threadId(),
        multi.assistantEntryId(),
        null,
        multi.toolIds());
  }

  /**
   * 无 Model 父行的 TOOL baseline：ROOT -&gt; TURN_START(INPUT, frozen bash binding) -&gt; USER -&gt;
   * ASSISTANT(call-1)，挂一个 READY ToolInvocation，thread head 指向 assistant entry。
   *
   * <p>用于验证合法 Assistant 工具批次在没有任何 ModelInvocation 时仍可审批、执行与 Stop；Tool 的路径归属完全由
   * Thread/TurnStart/Assistant 决定。
   */
  static ToolBaseline seedModelFreeToolBaseline(InMemoryHarnessStore store) {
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
      InMemoryHarnessStore store, int toolCount) {
    return seedModelFreeToolBaseline(store, toolCount, "bash");
  }

  static ModelFreeMultiToolBaseline seedModelFreeToolBaseline(
      InMemoryHarnessStore store, int toolCount, String toolName) {
    if (toolCount <= 0) {
      throw new IllegalArgumentException("toolCount must be positive");
    }
    String[] callIds = new String[toolCount];
    for (int i = 0; i < toolCount; i++) {
      callIds[i] = toolCount == 1 ? "call-1" : "call-" + i;
    }
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long turnStartEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          ThreadState thread = thread(threadId, sessionId, turnStartEntryId);
          tx.threads().insert(thread);
          Long userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          Long assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      sessionId,
                      userEntryId,
                      assistantPayload(toolName, callIds),
                      T1));
          List<Long> toolIds = new ArrayList<>(toolCount);
          List<ToolInvocation> invocations = new ArrayList<>(toolCount);
          for (int i = 0; i < toolCount; i++) {
            Long toolId = tx.nextId();
            toolIds.add(toolId);
            invocations.add(
                toolInvocation(
                    toolId,
                    threadId,
                    turnStartEntryId,
                    assistantEntryId,
                    i,
                    callIds[i],
                    T1,
                    toolName));
          }
          tx.tools().insert(invocations);
          tx.threads().update(thread.advanceHead(assistantEntryId, T2));
          return new ModelFreeMultiToolBaseline(
              sessionId,
              rootEntryId,
              turnStartEntryId,
              threadId,
              assistantEntryId,
              List.copyOf(toolIds));
        });
  }

  /** 将 TOOL baseline 上的 ToolInvocation 推进到 WAITING_APPROVAL（TOOL_ACTIVE 上下文）。 */
  static ToolInvocation setWaitingApproval(InMemoryHarnessStore store, ToolBaseline baseline) {
    return setWaitingApproval(store, baseline.toolId());
  }

  /** 将指定 id 的 ToolInvocation 推进到 WAITING_APPROVAL（多 sibling 的 TOOL_ACTIVE 上下文）。 */
  static ToolInvocation setWaitingApproval(InMemoryHarnessStore store, Long toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation waiting = tool.requestApproval("tool approval requested", null, T3);
          tx.tools().update(List.of(waiting));
          return waiting;
        });
  }

  /** 将 ToolInvocation 标记为 terminal 但未应用结果（TOOL_TERMINAL_PENDING）。 */
  static ToolInvocation cancelTool(InMemoryHarnessStore store, ToolBaseline baseline) {
    return cancelTool(store, baseline.toolId());
  }

  /** 将指定 id 的 ToolInvocation 标记为 terminal CANCELLED 但未应用结果。 */
  static ToolInvocation cancelTool(InMemoryHarnessStore store, Long toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation cancelled = tool.cancel(toolError(), T3);
          tx.tools().update(List.of(cancelled));
          return cancelled;
        });
  }

  /** 将指定 id 的 ToolInvocation 从 READY 经 RUNNING 推进到 terminal UNKNOWN（outcome 尚未物化）。 */
  static ToolInvocation unknownTool(InMemoryHarnessStore store, Long toolId) {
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
  static ToolInvocation approveTool(InMemoryHarnessStore store, Long toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated = tool.markApprovalNotRequired(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 将已完成 approval preflight 的 tool 从 READY 推进到 RUNNING（attempt 推进到 1）。 */
  static ToolInvocation markRunningTool(InMemoryHarnessStore store, Long toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated = tool.markRunning(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 在一次可重试尝试后将 RUNNING 转回 READY；已确认的 attempt 保持为正值。 */
  static ToolInvocation retryReadyTool(InMemoryHarnessStore store, Long toolId) {
    return store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation updated = tool.retryReady(T3);
          tx.tools().update(List.of(updated));
          return updated;
        });
  }

  /** 将指定 tool 从 RUNNING 推进到 SUCCEEDED 并携带真实 result，但 result 尚未挂载。 */
  static ToolInvocation succeedTool(InMemoryHarnessStore store, Long toolId) {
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
  static ToolInvocation markApprovalNotRequired(InMemoryHarnessStore store, ToolBaseline baseline) {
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
      InMemoryHarnessStore store, boolean headAtTurnEnd) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long turnStartEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(turnStartEntry(turnStartEntryId, sessionId, rootEntryId, T1, threadId));
          ThreadState thread =
              thread(threadId, sessionId, headAtTurnEnd ? turnStartEntryId : rootEntryId);
          tx.threads().insert(thread);
          Long userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, sessionId, turnStartEntryId, T1));
          Long assistantEntryId = tx.nextId();
          tx.entries().insert(assistantEntry(assistantEntryId, sessionId, userEntryId, T1));
          Long turnEndEntryId = tx.nextId();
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
  static Long seedForeignRoot(InMemoryHarnessStore store) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          return rootEntryId;
        });
  }

  /** 在同一 Session 内增加一条 Thread，指向现有 head Entry；名称须与 Session 内其他根不同。 */
  static Long seedThreadAt(InMemoryHarnessStore store, Long headEntryId) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          Long sessionId = tx.entries().loadPath(headEntryId).root().sessionId();
          tx.threads().insert(thread(id, sessionId, headEntryId, "sibling", false));
          return id;
        });
  }

  /** 在同一 Session 内增加一条启用 YOLO 的 Thread，指向现有 head Entry。 */
  static Long seedYoloThreadAt(InMemoryHarnessStore store, Long headEntryId) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          Long sessionId = tx.entries().loadPath(headEntryId).root().sessionId();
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
  static Long seedWaitingChildrenParent(InMemoryHarnessStore store) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long threadId = tx.nextId();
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
                      null,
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
  static Long seedChildTurnStart(InMemoryHarnessStore store, Long sessionId, Long parentEntryId) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          tx.entries().insert(turnStartEntry(id, sessionId, parentEntryId, T1, OWNER_THREAD_ID));
          return id;
        });
  }

  /** 在 thread 上插入一条 QUEUED command（必须是尚无 command 的全新 thread）。 */
  static void seedQueuedCommand(
      InMemoryHarnessStore store,
      Long threadId,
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
                          tx.nextId(), threadId, thread.headEntryId(), settings()),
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
  static void seedThreadWork(InMemoryHarnessStore store, Long threadId) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }

  /** 请求一条无 lease 的 TOOL Work 行。 */
  static void seedToolWork(InMemoryHarnessStore store, Long toolId) {
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().find(toolId).orElseThrow();
          tx.threads().lock(tool.threadId()).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.TOOL, toolId));
          return null;
        });
  }

  /** Claim THREAD Work 行，使其带有 active lease 而存在。 */
  static void seedClaimedThreadWork(InMemoryHarnessStore store, Long threadId) {
    seedThreadWork(store, threadId);
    store.transaction(
        tx -> {
          tx.work()
              .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), Duration.between(T0, T3), null);
          return null;
        });
  }

  static Session session(Long id) {
    return new Session(id, "session-" + id, T0);
  }

  static Entry rootEntry(Long id, Long sessionId) {
    return new Entry(id, sessionId, null, new RootPayload(settings()), T0);
  }

  static Entry turnStartEntry(Long id, Long sessionId, Long parentId, Instant createdAt) {
    return turnStartEntry(id, sessionId, parentId, createdAt, OWNER_THREAD_ID);
  }

  static Entry turnStartEntry(
      Long id, Long sessionId, Long parentId, Instant createdAt, Long ownerThreadId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        TurnStartPayload.execution(
            TurnStartReason.INPUT,
            settings(),
            ownerThreadId,
            TurnControlCommands.identity(id, ownerThreadId, parentId, settings())),
        createdAt);
  }

  static Entry userMessageEntry(Long id, Long sessionId, Long parentId, Instant createdAt) {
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
      Long id, Long sessionId, Long parentId, Instant createdAt, String... toolCallIds) {
    return new Entry(id, sessionId, parentId, assistantPayload(toolCallIds), createdAt);
  }

  static MessagePayload assistantPayload(String... toolCallIds) {
    return assistantPayload("bash", toolCallIds);
  }

  private static MessagePayload assistantPayload(String toolName, String... toolCallIds) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (String toolCallId : toolCallIds) {
      contents.add(
          new ToolCallMessageContent(toolCallId, toolName, toolName, toolArguments(toolName)));
    }
    contents.add(new TextMessageContent("assistant reply"));
    GenerationStopReason stopReason =
        toolCallIds.length > 0 ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE;
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, contents),
        assistantMetadata(stopReason),
        null);
  }

  private static String toolArguments(String toolName) {
    return "task".equals(toolName)
        ? "{\"title\":\"Review task\",\"subagent_type\":\"agent\",\"prompt\":\"task\"}"
        : "{}";
  }

  static Entry turnEndEntry(
      Long id,
      Long sessionId,
      Long parentId,
      Instant createdAt,
      Long turnStartEntryId,
      boolean continueModel) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, continueModel, null),
        createdAt);
  }

  static ThreadState thread(Long id, Long sessionId, Long headEntryId) {
    return thread(id, sessionId, headEntryId, "main", false);
  }

  static ThreadState thread(Long id, Long sessionId, Long headEntryId, boolean yoloEnabled) {
    return thread(id, sessionId, headEntryId, "main", yoloEnabled);
  }

  static ThreadState thread(
      Long id, Long sessionId, Long headEntryId, String name, boolean yoloEnabled) {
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
        null,
        ThreadExecutionControl.RUNNABLE,
        0L,
        1,
        0,
        T0,
        T0);
  }

  static ThreadCommand withConsumedTurnStart(ThreadCommand command, Long turnStartEntryId) {
    return command.markApplied(turnStartEntryId);
  }

  static UserMessageCommandPayload userMessagePayload(String text) {
    return new UserMessageCommandPayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))));
  }

  static ToolInvocation toolInvocation(
      Long id,
      Long threadId,
      Long turnStartEntryId,
      Long assistantEntryId,
      int callIndex,
      String toolCallId,
      Instant createdAt) {
    return toolInvocation(
        id, threadId, turnStartEntryId, assistantEntryId, callIndex, toolCallId, createdAt, "bash");
  }

  static ToolInvocation toolInvocation(
      Long id,
      Long threadId,
      Long turnStartEntryId,
      Long assistantEntryId,
      int callIndex,
      String toolCallId,
      Instant createdAt,
      String toolName) {
    return new ToolInvocation(
        id,
        threadId,
        turnStartEntryId,
        assistantEntryId,
        callIndex,
        new ToolCall(toolCallId, toolName, toolArguments(toolName)),
        new ToolBinding(toolDefinition(toolName), EnvironmentSupport.NONE, null, null, null),
        ToolInvocationStatus.READY,
        0,
        null,
        null,
        null,
        createdAt,
        createdAt,
        null);
  }

  static ExecutionSelection executionSelection() {
    return new ExecutionSelection("fake", "{}");
  }

  static BranchSettings settings() {
    return new BranchSettings(AGENT_ID, executionSelection());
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

  private static ModelDescriptor modelDescriptor() {
    return new ModelDescriptor(
        21L, 22L, "model", Set.of(ModelInputModality.TEXT), true, true, false, false);
  }

  static ToolBinding hostBinding() {
    return new ToolBinding(toolDefinition("bash"), EnvironmentSupport.NONE, null, null, null);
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
  static void inTransaction(InMemoryHarnessStore store, Consumer<HarnessStore.Transaction> body) {
    store.transaction(
        tx -> {
          body.accept(tx);
          return null;
        });
  }

  /** Stop 结果为 STOPPED（非 replay，且返回了请求目标自己的持久回执）。 */
  static void assertStopped(StopResult result) {
    assertFalse(result.replayed());
    assertEquals(ThreadExecutionControl.STOPPED, result.thread().executionControl());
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
}
