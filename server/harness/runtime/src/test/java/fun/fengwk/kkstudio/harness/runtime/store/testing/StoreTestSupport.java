package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultReason;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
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
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinProjector;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 面向 store 测试的小型独立 fixture builder 与 baseline 种子。
 *
 * <p>每个 builder 只构造一个独立 record；baseline 方法按事务语义原子写入最小合法组合（Session + ROOT + Thread，或再带一个 open
 * TURN_START）。测试通过 {@link #inTransaction} 复用 void 事务体，避免每个 lambda 手写 {@code return null}。
 */
public final class StoreTestSupport {

  static final EnvironmentId ENV_ID = EnvironmentId.of(TestIds.id(901L));
  public static final Long OWNER_THREAD_ID = TestIds.id(10L);
  public static final int CONTEXT_WINDOW = 100_000;
  public static final int MAX_OUTPUT_TOKENS = 16_384;
  public static final Instant T0 = Instant.ofEpochMilli(1000);
  public static final Instant T1 = Instant.ofEpochMilli(2000);
  public static final Instant T2 = Instant.ofEpochMilli(3000);
  public static final Instant T3 = Instant.ofEpochMilli(4000);
  public static final Instant T4 = Instant.ofEpochMilli(5000);
  public static final Instant T5 = Instant.ofEpochMilli(6000);

  /** 测试种子线程的合法 64 位小写 SHA-256 creation request hash（非 accept 路径的固定身份键）。 */
  public static final String CREATION_REQUEST_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private StoreTestSupport() {}

  /** 按 invocationId 读取固定 join receipt（未匹配时 receipt 字段为空）。 */
  public static Optional<ThreadJoin> findJoin(HarnessStore store, Long invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return store.transaction(tx -> tx.joins().find(invocationId));
  }

  public static ThreadJoin requireJoin(HarnessStore store, Long invocationId) {
    return findJoin(store, invocationId).orElseThrow();
  }

  /** 从已匹配的固定结果 head 和原始源 command 投影回执，不读取子线程当前 head。 */
  public static Optional<ThreadJoinReceipt> projectJoinReceipt(
      HarnessStore store, Long invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return store.transaction(
        tx ->
            tx.joins()
                .find(invocationId)
                .flatMap(join -> ThreadJoinProjector.INSTANCE.project(tx, join)));
  }

  public static ThreadJoinReceipt requireJoinReceipt(HarnessStore store, Long invocationId) {
    return projectJoinReceipt(store, invocationId).orElseThrow();
  }

  /** 运行 void transaction 体，便于测试使用 statement lambda。 */
  public static void inTransaction(HarnessStore store, Consumer<HarnessStore.Transaction> body) {
    store.transaction(
        tx -> {
          body.accept(tx);
          return null;
        });
  }

  /**
   * 测试专用：按 Thread 的 {@code nextCommandSequence} 逐条读取历史 Command，保持 sequence 升序。
   *
   * <p>测试依赖已分配的 sequence 区间与单条读取。Thread 不存在时返回空列表。
   */
  public static List<ThreadCommand> loadCommandsByThread(
      HarnessStore.Transaction tx, Long threadId) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(threadId, "threadId");
    return tx.threads()
        .find(threadId)
        .map(
            thread -> {
              List<ThreadCommand> commands = new ArrayList<>();
              for (long sequence = 1; sequence < thread.nextCommandSequence(); sequence++) {
                tx.commands().find(threadId, sequence).ifPresent(commands::add);
              }
              return List.copyOf(commands);
            })
        .orElse(List.of());
  }

  /**
   * 在独立事务中读取 Thread 的历史 Command；语义见 {@link #loadCommandsByThread(HarnessStore.Transaction, Long)}。
   */
  public static List<ThreadCommand> loadCommandsByThread(HarnessStore store, Long threadId) {
    Objects.requireNonNull(store, "store");
    return store.transaction(tx -> loadCommandsByThread(tx, threadId));
  }

  /** 最小已提交 baseline：包含 ROOT 的一个 session，以及指向该 ROOT 的一个 thread。 */
  public record Baseline(Long sessionId, Long rootEntryId, Long threadId) {}

  /** 包含一条开放的 TURN_START chain 的 baseline；thread head 指向该 TURN_START。 */
  public record TurnBaseline(
      Long sessionId, Long rootEntryId, Long turnStartEntryId, Long threadId) {}

  public static Baseline seedThreadBaseline(HarnessStore store) {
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

  public static TurnBaseline seedTurnBaseline(HarnessStore store) {
    return seedTurnBaseline(store, List.of());
  }

  public static TurnBaseline seedTurnBaseline(HarnessStore store, List<ToolBinding> toolBindings) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long turnStartEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.entries()
              .insert(
                  new Entry(
                      turnStartEntryId,
                      sessionId,
                      rootEntryId,
                      resolvedTurnStartPayload(threadId, toolBindings),
                      T1));
          tx.threads().insert(thread(threadId, sessionId, turnStartEntryId));
          return new TurnBaseline(sessionId, rootEntryId, turnStartEntryId, threadId);
        });
  }

  /** 在分支上追加一轮已闭合的输入回合，返回可作为 Fork 切点的 TURN_END。 */
  public static Long appendClosedInputTurn(HarnessStore store, Baseline baseline) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          Long startId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      resolvedTurnStartPayload(baseline.threadId()),
                      T1));
          Long userId = tx.nextId();
          tx.entries()
              .insert(new Entry(userId, baseline.sessionId(), startId, userMessagePayload(), T2));
          Long assistantId = tx.nextId();
          tx.entries()
              .insert(new Entry(assistantId, baseline.sessionId(), userId, assistantPayload(), T3));
          Long endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      baseline.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          startId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T4));
          tx.threads().update(thread.advanceHead(endId, T4));
          return endId;
        });
  }

  /** 在 {@code parentEntryId} 下插入一个带新 id 的子 Entry，并返回该 id。 */
  public static Long insertChildEntry(
      HarnessStore store, Long sessionId, Long parentEntryId, EntryPayload payload) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          tx.entries().insert(new Entry(id, sessionId, parentEntryId, payload, T1));
          return id;
        });
  }

  public static Session session(Long id) {
    return new Session(id, "session-" + id, T0);
  }

  public static Entry rootEntry(Long id, Long sessionId) {
    return new Entry(id, sessionId, null, rootPayload(), T0);
  }

  static Entry turnStartEntry(Long id, Long sessionId, Long parentId, Instant createdAt) {
    return new Entry(id, sessionId, parentId, turnStartPayload(), createdAt);
  }

  /**
   * 带 owner Thread 的 TURN_START，用于满足「consumed turn start ownerThreadId 必须等于 command threadId」的新契约。
   */
  static Entry turnStartEntry(
      Long id, Long sessionId, Long parentId, Long ownerThreadId, Instant createdAt) {
    return new Entry(id, sessionId, parentId, resolvedTurnStartPayload(ownerThreadId), createdAt);
  }

  public static Entry assistantEntry(
      Long id, Long sessionId, Long parentId, Instant createdAt, String... toolCallIds) {
    return new Entry(id, sessionId, parentId, assistantPayload(toolCallIds), createdAt);
  }

  static Entry toolResultEntry(
      Long id,
      Long sessionId,
      Long parentId,
      Instant createdAt,
      Long toolInvocationId,
      Long assistantEntryId,
      int callIndex,
      String toolCallId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        toolResultPayload(toolInvocationId, assistantEntryId, callIndex, toolCallId),
        createdAt);
  }

  static EntryPayload rootPayload() {
    return new RootPayload(branchSettings());
  }

  public static EntryPayload turnStartPayload() {
    return new TurnStartPayload(TurnStartReason.INPUT, branchSettings(), OWNER_THREAD_ID);
  }

  public static EntryPayload resolvedTurnStartPayload(Long ownerThreadId) {
    return resolvedTurnStartPayload(ownerThreadId, List.of());
  }

  public static EntryPayload resolvedTurnStartPayload(
      Long ownerThreadId, List<ToolBinding> toolBindings) {
    return TurnStartPayload.execution(
        TurnStartReason.INPUT,
        branchSettings(),
        ownerThreadId,
        TurnControlCommands.identity(
            ownerThreadId, ownerThreadId, ownerThreadId, branchSettings()));
  }

  /** ASSISTANT MESSAGE payload；{@code toolCallIds} 会按顺序变成 ToolCall 内容。 */
  public static EntryPayload assistantPayload(String... toolCallIds) {
    return assistantPayloadForTool("bash", toolCallIds);
  }

  public static EntryPayload assistantPayloadForTool(String toolName, String... toolCallIds) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (String toolCallId : toolCallIds) {
      contents.add(new ToolCallMessageContent(toolCallId, toolName, toolName, "{}"));
    }
    contents.add(new TextMessageContent("assistant reply"));
    GenerationStopReason stopReason =
        toolCallIds.length > 0 ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE;
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, contents),
        assistantMetadata(stopReason),
        null);
  }

  public static ProviderResponse assistantResponse(String... toolCallIds) {
    List<ProviderToolCall> calls = new ArrayList<>();
    for (String toolCallId : toolCallIds) {
      calls.add(new ProviderToolCall(toolCallId, "bash", "{}"));
    }
    return new ProviderResponse(
        "assistant reply",
        "",
        calls,
        calls.isEmpty() ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE,
        new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
        "req-1",
        null);
  }

  public static EntryPayload assistantErrorPayload() {
    return new AssistantErrorPayload(
        new AssistantError(ProviderErrorKind.INVALID_REQUEST.name(), "model failed"), null);
  }

  public static EntryPayload assistantAbortedPayload() {
    return new AssistantAbortedPayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("partial"))));
  }

  public static EntryPayload userMessagePayload() {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
        null,
        null);
  }

  /** TOOL MESSAGE payload，其 metadata 与给定的 assistant entry / callIndex / call id 匹配。 */
  public static EntryPayload toolResultPayload(
      Long toolInvocationId, Long assistantEntryId, int callIndex, String toolCallId) {
    return toolResultPayload(
        toolInvocationId, assistantEntryId, callIndex, toolCallId, ToolResultStatus.SUCCEEDED);
  }

  /** TOOL MESSAGE payload，带显式 terminal status（必须精确映射所关联 invocation 的 status）。 */
  public static EntryPayload toolResultPayload(
      Long toolInvocationId,
      Long assistantEntryId,
      int callIndex,
      String toolCallId,
      ToolResultStatus status) {
    return toolResultPayload(
        toolInvocationId, assistantEntryId, callIndex, toolCallId, status, "bash");
  }

  public static EntryPayload toolResultPayload(
      Long toolInvocationId,
      Long assistantEntryId,
      int callIndex,
      String toolCallId,
      ToolResultStatus status,
      String rendererKey) {
    ToolResultMessageContent content =
        new ToolResultMessageContent(
            toolCallId, "bash", rendererKey, List.of(new TextMessageContent("ok")), false, "{}");
    ToolResultMetadata metadata =
        new ToolResultMetadata(toolInvocationId, assistantEntryId, callIndex, status, null, null);
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.TOOL, List.of(content)), null, metadata);
  }

  /** 用于 history-normalization 的合成 ToolResult entry；禁止关联真实 ToolInvocation。 */
  public static EntryPayload syntheticToolResultPayload(
      Long assistantEntryId, int callIndex, String toolCallId) {
    ToolResultMessageContent content =
        new ToolResultMessageContent(
            toolCallId, "bash", "bash", List.of(new TextMessageContent("ok")), false, "{}");
    ToolResultMetadata metadata =
        new ToolResultMetadata(
            null,
            assistantEntryId,
            callIndex,
            ToolResultStatus.UNKNOWN,
            ToolResultReason.HISTORY_CUT,
            null);
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.TOOL, List.of(content)), null, metadata);
  }

  static ThreadState thread(Long id, Long sessionId, Long headEntryId) {
    return threadState(id, sessionId, headEntryId, 1, 0, T0, T0);
  }

  /**
   * 同一 Session 内的额外执行根 Thread（sibling / 多 Thread 场景）：名称由调用方显式给出，必须与同 Session 其他根不同， 否则违反 {@code
   * uk_harness_thread_root_name} 部分唯一索引。
   */
  public static ThreadState siblingRoot(Long id, Long sessionId, Long headEntryId, String name) {
    return threadState(id, sessionId, headEntryId, name, false, 1, 0, T0, T0);
  }

  /** 允许显式指定 next sequence / version 与时间的 ThreadState 构造（契约测试模拟已推进的 Thread）。 */
  /** Builds a next sequence and execution control transition with the official constructor. */
  public static ThreadState withReservedSequences(
      ThreadState stored, int count, ThreadExecutionControl control, Instant now) {
    return new ThreadState(
        stored.id(),
        stored.sessionId(),
        stored.parentThreadId(),
        stored.headEntryId(),
        stored.creationRequestHash(),
        stored.name(),
        stored.rootThreadId(),
        stored.yoloEnabledBy(),
        stored.kind(),
        stored.maxOutputTokens(),
        control,
        stored.inputThroughSequence(),
        stored.nextCommandSequence() + count,
        stored.version() + 1,
        stored.createdAt(),
        now);
  }

  public static ThreadState threadState(
      Long id,
      Long sessionId,
      Long headEntryId,
      long nextCommandSequence,
      long version,
      Instant createdAt,
      Instant updatedAt) {
    return threadState(
        id,
        sessionId,
        headEntryId,
        "main",
        false,
        nextCommandSequence,
        version,
        createdAt,
        updatedAt);
  }

  /** 允许显式指定 YOLO runtime policy、next sequence / version 与时间的 ThreadState 构造。 */
  public static ThreadState threadState(
      Long id,
      Long sessionId,
      Long headEntryId,
      boolean yoloEnabled,
      long nextCommandSequence,
      long version,
      Instant createdAt,
      Instant updatedAt) {
    return threadState(
        id,
        sessionId,
        headEntryId,
        "main",
        yoloEnabled,
        nextCommandSequence,
        version,
        createdAt,
        updatedAt);
  }

  /** 允许显式指定名称、YOLO runtime policy、next sequence / version 与时间的 ThreadState 构造。 */
  public static ThreadState threadState(
      Long id,
      Long sessionId,
      Long headEntryId,
      String name,
      boolean yoloEnabled,
      long nextCommandSequence,
      long version,
      Instant createdAt,
      Instant updatedAt) {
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
        nextCommandSequence,
        version,
        createdAt,
        updatedAt);
  }

  /**
   * 命令 helper：构造签名为 {@code (threadId, sequence, idempotencyKey)} 的 ThreadCommand。 idempotencyKey
   * 必须为非空 UUID。
   */
  public static ThreadCommand command(Long threadId, long sequence, UUID idempotencyKey) {
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER, List.of(new TextMessageContent("message " + sequence))));
    return new ThreadCommand(
        threadId,
        sequence,
        payload,
        idempotencyKey,
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        null,
        null,
        null,
        T0);
  }

  /** NOTIFICATION 命令；其结构化结果必须与物化 NOTIFICATION Entry 完全一致。 */
  static ThreadCommand notificationCommand(
      Long threadId,
      long sequence,
      UUID idempotencyKey,
      UUID notificationId,
      NotificationKind kind,
      Long sourceThreadId) {
    NotificationCommandPayload payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                notificationId,
                kind,
                sourceThreadId,
                jobReceipt(kind, sourceThreadId),
                taskBudget(kind)));
    return new ThreadCommand(
        threadId,
        sequence,
        payload,
        idempotencyKey,
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        null,
        null,
        null,
        T0,
        null,
        CommandKeyKind.JOB_RESULT);
  }

  /** JOB_WAIT_REMINDER 携带固定步数预算；同一来源的命令与 Entry 得到相同预算。 */
  private static JobWaitReminder taskBudget(NotificationKind kind) {
    return kind == NotificationKind.JOB_WAIT_REMINDER
        ? new JobWaitReminder(
            3, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 5, "Shell job")))
        : null;
  }

  /** 只有 JOB_RESULT 携带回执；同一来源的命令与 Entry 得到相同回执。 */
  private static JobReceipt jobReceipt(NotificationKind kind, Long sourceThreadId) {
    if (kind != NotificationKind.JOB_RESULT) {
      return null;
    }
    return new JobReceipt(
        sourceThreadId.toString(),
        JobKind.SUBAGENT,
        JobStatus.COMPLETED,
        "job",
        null,
        sourceThreadId,
        null,
        null,
        null,
        JobSource.KK);
  }

  /** 物化到历史的 NOTIFICATION Entry。 */
  static Entry notificationEntry(
      Long id,
      Long sessionId,
      Long parentId,
      UUID notificationId,
      NotificationKind kind,
      Long sourceThreadId,
      Instant createdAt) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new NotificationPayload(
            notificationId,
            kind,
            sourceThreadId,
            jobReceipt(kind, sourceThreadId),
            taskBudget(kind)),
        createdAt);
  }

  /** 返回仅设置了 consumed marker 的 command；其余身份信息保持不变。 */
  public static ThreadCommand withConsumedTurnStart(ThreadCommand command, Long turnStartEntryId) {
    return command.markApplied(turnStartEntryId);
  }

  /** 返回仅设置了 cancelled marker（stopRequestId + cancelledAt 成对）的 command；其余身份信息保持不变。 */
  static ThreadCommand withCancelledAt(
      ThreadCommand command, UUID stopRequestId, Instant cancelledAt) {
    return new ThreadCommand(
        command.threadId(),
        command.sequence(),
        command.payload(),
        command.idempotencyKey(),
        command.requestHash(),
        null,
        stopRequestId,
        cancelledAt,
        command.createdAt(),
        null,
        command.keyKind());
  }

  /** READY（非 terminal）或 CANCELLED（terminal）的 tool invocation。 */
  public static ToolInvocation toolInvocation(
      Long id,
      Long threadId,
      Long turnStartEntryId,
      Long assistantEntryId,
      int callIndex,
      String toolCallId,
      ToolInvocationStatus status,
      Instant createdAt) {
    if (status != ToolInvocationStatus.READY && status != ToolInvocationStatus.CANCELLED) {
      throw new IllegalArgumentException("fixture supports READY and CANCELLED only");
    }
    ToolInvocationError error = status == ToolInvocationStatus.CANCELLED ? toolError() : null;
    return new ToolInvocation(
        id,
        threadId,
        turnStartEntryId,
        assistantEntryId,
        callIndex,
        toolCall(toolCallId),
        hostBinding(),
        status,
        0,
        null,
        null,
        error,
        createdAt,
        createdAt,
        null);
  }

  /** 复制 invocation，仅替换冻结 binding 的 rendererKey。 */
  public static ToolInvocation withRendererKey(ToolInvocation invocation, String rendererKey) {
    ToolDescriptor descriptor = invocation.binding().descriptor();
    AgentToolDefinition definition = invocation.binding().definition();
    ToolBinding binding =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    descriptor.name(),
                    descriptor.description(),
                    rendererKey,
                    descriptor.inputSchema(),
                    descriptor.sideEffect(),
                    descriptor.defaultTimeout()),
                definition.visibility()),
            invocation.binding().environmentSupport(),
            invocation.binding().environmentId(),
            invocation.binding().environmentName(),
            invocation.binding().workdir(),
            invocation.binding().externalSource());
    return new ToolInvocation(
        invocation.id(),
        invocation.threadId(),
        invocation.turnStartEntryId(),
        invocation.assistantEntryId(),
        invocation.callIndex(),
        invocation.call(),
        binding,
        invocation.status(),
        invocation.attempt(),
        invocation.approval(),
        invocation.result(),
        invocation.error(),
        invocation.createdAt(),
        invocation.updatedAt(),
        invocation.inputReceipt(),
        invocation.taskChildThreadId());
  }

  public static ExecutionSelection executionSelection() {
    return new ExecutionSelection("builtin", "{\"modelId\":\"1\",\"variant\":\"v1\"}");
  }

  public static final Long AGENT_ID = TestIds.id(901);

  public static BranchSettings branchSettings() {
    return new BranchSettings(AGENT_ID, executionSelection());
  }

  public static ToolCall toolCall(String toolCallId) {
    return toolCall(toolCallId, "{}");
  }

  public static ToolCall toolCall(String toolCallId, String argumentsJson) {
    return new ToolCall(toolCallId, "bash", argumentsJson);
  }

  private static ToolInvocationError toolError() {
    return new ToolInvocationError("CANCELLED", "cancelled");
  }

  private static AssistantMessageMetadata assistantMetadata(GenerationStopReason stopReason) {
    return new AssistantMessageMetadata(
        stopReason, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L));
  }

  /** {@code ask_user} 的冻结问卷原文。 */
  public static final String ASK_USER_QUESTIONNAIRE =
      "{\"questions\":[{\"question\":\"which"
          + " plan?\",\"options\":[{\"label\":\"fast\"},{\"label\":\"safe\"}]}]}";

  /** 人工输入工具 {@code ask_user} 的 binding。 */
  public static ToolBinding askUserBinding() {
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "ask_user",
                "ask the user a questionnaire",
                "ask_user",
                new InputSchema("arguments", Map.of(), Set.of(), true),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  public static ToolBinding hostBinding() {
    return new ToolBinding(
        new AgentToolDefinition(toolDescriptor("bash"), ToolVisibility.SELECTABLE),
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

  /** 登记后台 shell 并安排执行；与生产登记同序：先写任务记录，后请求 JOB Work。 */
  public static ShellJobLimits.Admission registerShellJob(
      HarnessStore.Transaction tx, ShellJob job) {
    ShellJobLimits.Admission admission = tx.shellJobs().insert(job);
    if (admission == ShellJobLimits.Admission.ACCEPTED) {
      ShellJobs.schedule(tx, job);
    }
    return admission;
  }
}
