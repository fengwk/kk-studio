package fun.fengwk.kkstudio.platformtest.harness;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.UnconfirmedExecution;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadLiveState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 测试专用最小合法 Harness Runtime domain facts（web 层映射测试基座）。 */
public final class HarnessRuntimeTestFixtures {

  public static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private static final UUID OWNER_THREAD_ID = id(10);
  private static final String CREATION_REQUEST_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  /** 规范测试身份：低 64 位递增，便于断言。 */
  public static UUID id(long value) {
    return new UUID(0L, value);
  }

  public static String idText(long value) {
    return id(value).toString();
  }

  private HarnessRuntimeTestFixtures() {}

  /** 可继续增删键的执行设置 JSON object。 */
  public static ObjectNode jsonObject() {
    return JsonNodeFactory.instance.objectNode();
  }

  /** 由测试值构造执行设置 JSON object。 */
  public static ObjectNode jsonObject(Map<String, ?> values) {
    return (ObjectNode) StrictJson.standard().tree(values);
  }

  public static BranchSettings settings() {
    return new BranchSettings(
        "default-assistant", BuiltinExecution.of(new ModelSelection("gpt-5", "default")));
  }

  public static Entry rootEntry() {
    return new Entry(id(1), id(1), null, new RootPayload(settings()), NOW);
  }

  public static Entry turnStartEntry() {
    return turnStartEntry(OWNER_THREAD_ID);
  }

  /** 指定 owner 的 TURN_START：generation 归属校验要求 Thread、open Turn 与 generation 三者一致。 */
  public static Entry turnStartEntry(UUID ownerThreadId) {
    return new Entry(
        id(2),
        id(1),
        id(1),
        new TurnStartPayload(TurnStartReason.INPUT, settings(), ownerThreadId),
        NOW);
  }

  public static Entry userMessageEntry() {
    MessagePayload payload =
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
            null,
            null);
    return new Entry(id(3), id(1), id(2), payload, NOW);
  }

  /** 无 tool call 的 ASSISTANT 结果（用于 COMPLETED TURN_END 前置）。 */
  public static Entry plainAssistantEntry() {
    MessagePayload payload =
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("ok"))),
            new AssistantMessageMetadata(GenerationStopReason.COMPLETE, usage(), null),
            null);
    return new Entry(id(4), id(1), id(3), payload, NOW);
  }

  public static ThreadState thread(UUID headEntryId) {
    return thread(id(1), headEntryId);
  }

  public static ThreadState thread(UUID id, UUID headEntryId) {
    return thread(id, null, ThreadExecutionControl.RUNNABLE, headEntryId);
  }

  /** 可执行（RUNNABLE）且本地仍有执行的 Thread：投影出模型/工具/排队等非 IDLE 状态。 */
  public static ThreadState activeThread(UUID id, UUID headEntryId) {
    return thread(id, null, ThreadExecutionControl.RUNNABLE, headEntryId);
  }

  /** 显式停止（STOPPED）的 Thread：不再启动模型执行，对外状态为 STOPPED。 */
  public static ThreadState stoppedThread(UUID id, UUID headEntryId) {
    return thread(id, null, ThreadExecutionControl.STOPPED, headEntryId);
  }

  /** 显式指定不可变执行父关系与持久执行控制的 Thread（根 Thread 传 null 父）。 */
  public static ThreadState thread(
      UUID id, UUID parentThreadId, ThreadExecutionControl executionControl, UUID headEntryId) {
    return new ThreadState(
        id,
        id(1),
        parentThreadId,
        headEntryId,
        CREATION_REQUEST_HASH,
        "thread",
        parentThreadId == null ? id : parentThreadId,
        parentThreadId == null ? id(1) : null,
        parentThreadId == null ? ThreadKind.USER : ThreadKind.SUBAGENT,
        ThreadConstraints.NONE,
        executionControl,
        0L,
        4,
        3,
        NOW,
        NOW);
  }

  /** rename 后的 Thread state：name 替换为 "new thread name"、version 由 3 精确递增到 4。 */
  public static ThreadState renamedThread(UUID id) {
    return new ThreadState(
        id,
        id(1),
        null,
        id(1),
        CREATION_REQUEST_HASH,
        "new thread name",
        id,
        id(1),
        ThreadKind.USER,
        ThreadConstraints.NONE,
        ThreadExecutionControl.RUNNABLE,
        0L,
        4,
        4,
        NOW,
        NOW);
  }

  public static Session session() {
    return new Session(id(1), "session", NOW);
  }

  public static ThreadSnapshot snapshot(
      ThreadState thread,
      EntryPath path,
      List<ThreadCommand> commands,
      GenerationProjection generation,
      List<ToolInvocation> toolSiblings,
      ThreadLiveState liveState,
      List<StoppedThreadReceipt> stoppedReceipts,
      int runningSubagentCount,
      boolean continuationBlocked,
      List<UnconfirmedExecution> exitFacts,
      boolean inFlightInterrupted) {
    return snapshot(
        thread,
        EntryCurrentState.from(path),
        new EntrySlice(null, path.entries()),
        commands,
        generation,
        toolSiblings,
        liveState,
        stoppedReceipts,
        runningSubagentCount,
        continuationBlocked,
        exitFacts,
        inFlightInterrupted);
  }

  /** 完整快照构造：增量读取需要自定义 current state 与 Entry slice。 */
  public static ThreadSnapshot snapshot(
      ThreadState thread,
      EntryCurrentState currentState,
      EntrySlice entrySlice,
      List<ThreadCommand> commands,
      GenerationProjection generation,
      List<ToolInvocation> toolSiblings,
      ThreadLiveState liveState,
      List<StoppedThreadReceipt> stoppedReceipts,
      int runningSubagentCount,
      boolean continuationBlocked,
      List<UnconfirmedExecution> exitFacts,
      boolean inFlightInterrupted) {
    return new ThreadSnapshot(
        thread,
        currentState,
        entrySlice,
        commands,
        generation,
        toolSiblings,
        Map.of(),
        liveState,
        stoppedReceipts,
        runningSubagentCount,
        continuationBlocked,
        exitFacts,
        inFlightInterrupted);
  }

  /** IDLE 快照：仅 ROOT，无 open Turn、无 Invocation。 */
  public static ThreadSnapshot idleSnapshot() {
    EntryPath path = new EntryPath(List.of(rootEntry()));
    return snapshot(
        thread(id(1)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  /** rename 后的权威 IDLE 快照：Thread name/version 与 {@link #renamedThread} 一致。 */
  public static ThreadSnapshot renamedIdleSnapshot() {
    EntryPath path = new EntryPath(List.of(rootEntry()));
    return snapshot(
        renamedThread(id(1)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  /** IDLE 快照（指定 thread id）。 */
  public static ThreadSnapshot idleSnapshot(UUID threadId) {
    EntryPath path = new EntryPath(List.of(rootEntry()));
    return snapshot(
        thread(threadId, id(1)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  /** 带执行父关系的空闲快照：无本地工作和未完成的直接委派，活动状态为 IDLE。 */
  public static ThreadSnapshot idleParentSnapshot(UUID parentThreadId) {
    EntryPath path = new EntryPath(List.of(rootEntry()));
    return snapshot(
        thread(id(1), parentThreadId, ThreadExecutionControl.RUNNABLE, id(1)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  /** 无本地工作和未完成直接委派的停止快照：活动为 IDLE，执行控制为 STOPPED。 */
  public static ThreadSnapshot stoppedSnapshot() {
    EntryPath path = new EntryPath(List.of(rootEntry()));
    return snapshot(
        stoppedThread(id(1), id(1)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  /** 已接纳的用户输入尚未消费：RUNNABLE 下投影为待启动的 RUNNING。 */
  public static ThreadSnapshot queuedSnapshot() {
    EntryPath path = new EntryPath(List.of(rootEntry()));
    return snapshot(
        thread(id(1), null, ThreadExecutionControl.RUNNABLE, id(1)),
        path,
        List.of(queuedUserMessageCommand()),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  /**
   * 尚有 continuation 义务的 Thread 快照：ROOT -&gt; TURN_START -&gt; USER -&gt; ASSISTANT -&gt;
   * continueModel TURN_END，执行控制为 RUNNABLE。
   *
   * <p>续写义务属于当前 Thread，Runtime 将其活动投影为 RUNNING。
   */
  public static ThreadSnapshot continuationPendingSnapshot(UUID threadId) {
    Entry turnStart =
        new Entry(
            id(2),
            id(1),
            id(1),
            new TurnStartPayload(TurnStartReason.INPUT, settings(), threadId),
            NOW);
    Entry turnEnd =
        new Entry(
            id(5),
            id(1),
            id(4),
            new TurnEndPayload(id(2), TurnEndOutcome.COMPLETED, true, null, null),
            NOW);
    EntryPath path =
        new EntryPath(
            List.of(rootEntry(), turnStart, userMessageEntry(), plainAssistantEntry(), turnEnd));
    return snapshot(
        activeThread(threadId, id(5)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.CONTINUATION_DUE,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  public static ThreadSnapshot completedTurnSnapshot(UUID threadId) {
    Entry turnStart =
        new Entry(
            id(2),
            id(1),
            id(1),
            new TurnStartPayload(TurnStartReason.INPUT, settings(), threadId),
            NOW);
    Entry turnEnd =
        new Entry(
            id(5),
            id(1),
            id(4),
            new TurnEndPayload(id(2), TurnEndOutcome.COMPLETED, false, null, null),
            NOW);
    EntryPath path =
        new EntryPath(
            List.of(rootEntry(), turnStart, userMessageEntry(), plainAssistantEntry(), turnEnd));
    return snapshot(
        activeThread(threadId, id(5)),
        path,
        List.of(),
        null,
        List.of(),
        ThreadLiveState.IDLE_OR_HISTORICAL,
        List.of(),
        0,
        false,
        List.of(),
        false);
  }

  public static ModelUsage usage() {
    return new ModelUsage(11, 20, 5, 3, Map.of(3600L, 3L), 13L, 47L);
  }

  public static ProviderResponse toolCallResponse() {
    return new ProviderResponse(
        "",
        "",
        List.of(new ProviderToolCall("call-1", "web_search", "{}")),
        GenerationStopReason.COMPLETE,
        usage(),
        null,
        null,
        null);
  }

  /** 带 ToolCall 的 ASSISTANT 结果（TOOL_ACTIVE 快照 head）。 */
  public static Entry assistantEntry() {
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(new ToolCallMessageContent("call-1", "web_search", "web_search", "{}")));
    MessagePayload payload =
        new MessagePayload(
            message,
            new AssistantMessageMetadata(GenerationStopReason.COMPLETE, usage(), null),
            null);
    return new Entry(id(4), id(1), id(3), payload, NOW);
  }

  public static ToolInvocation waitingApprovalTool() {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "web_search",
            "search the web",
            "web_search",
            new InputSchema("search the web", Map.of(), Set.of(), true),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(30));
    ToolInvocationRequest request =
        new ToolInvocationRequest(
            new ToolCall("call-1", "web_search", "{}"),
            new ToolBinding(
                new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
                new ContributorBinding("test", "web-search"),
                EnvironmentSupport.NONE,
                null,
                null,
                null));
    return new ToolInvocation(
        id(100),
        id(10),
        id(11),
        id(4),
        0,
        request.call(),
        request.binding(),
        ToolInvocationStatus.WAITING_APPROVAL,
        0,
        ToolApproval.request(NOW, null, null),
        null,
        null,
        NOW,
        NOW);
  }

  /** unknown tool immediate FAILED 槽位：binding 为 null，但 durable ToolCall 身份仍必须完整投射。 */
  public static ToolInvocation unknownToolFailedInvocation() {
    return new ToolInvocation(
        id(101),
        id(10),
        id(11),
        id(4),
        0,
        new ToolCall("call-77", "unknown_tool", "{\"x\":1}"),
        null,
        ToolInvocationStatus.FAILED,
        0,
        null,
        null,
        new ToolInvocationError("FAILED", "unknown tool"),
        NOW,
        NOW);
  }

  public static ThreadCommand queuedUserMessageCommand() {
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))));
    return new ThreadCommand(
        id(1),
        4,
        payload,
        id(50),
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        null,
        null,
        null,
        NOW);
  }
}
