package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionBranchContract;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.util.ArrayList;
import java.util.List;

/**
 * package-private EntryPath turn-sequence validation state（KISS：非通用 workflow/state-machine）。
 *
 * <p>校验 open Turn 内的 entry 顺序与 TURN_END outcome 前置条件：ROOT 后模型消息必须位于 open TURN_START
 * 内（NATIVE_COMPACTION 审计事实透明除外）；INPUT turn 必须包含 USER/CUSTOM 输入，CONTINUATION 不消费外部输入。COMPACTION
 * branch 首轮只允许固定内部 摘要指令，后续只允许继续轮次及固定失败工具结果，不执行平台工具。普通 Assistant 结果只能出现一次；Tool 结果必须严格匹配 Assistant
 * ToolCall 的连续前缀。STOP、SYSTEM、SETTINGS 与 COMPACTION_START 只允许位于回合之间。父 Thread 的
 * COMPACTION_START…COMPACTION_END 是非 Turn 压缩协调区间：与任何 open Turn
 * 或其它压缩区间互斥，区间内只允许至多一个摘要/原生结果或错误事实，COMPLETED 关闭必须有与 mode 匹配的结果。路径可以在任意 prefix 截断。
 */
final class TurnPathValidator {

  private Entry openTurnStart;
  private Entry openCompactionStart;
  private CompactionMode openCompactionMode;
  private boolean compactionSummarySeen;
  private boolean nativeCompactionResultSeen;
  private TurnStartReason openReason;
  private boolean pendingNotificationInput;
  private boolean inputSeen;
  private boolean assistantSeen;
  private Entry assistantResultEntry;
  private List<ToolCallMessageContent> toolCalls;
  private int expectedCallIndex;
  private int expectedModelAttemptFailure;
  private boolean compactionBranchInstructionSeen;

  /** 按 root-to-head 顺序访问一个非 ROOT Entry。 */
  void visit(Entry entry) {
    EntryPayload payload = entry.payload();
    if (payload instanceof CompactionStartPayload start) {
      openCompaction(entry, start);
      return;
    }
    if (payload instanceof CompactionEndPayload end) {
      closeCompaction(end);
      return;
    }
    if (openCompactionStart != null) {
      visitInsideCompaction(payload);
      return;
    }
    if (payload instanceof NotificationPayload) {
      visitNotification();
      return;
    }
    if (payload instanceof SystemPayload) {
      requireBetweenTurns("SYSTEM");
      return;
    }
    if (payload instanceof SettingsPayload) {
      // SETTINGS 是安全边界上 append 的 branch settings 快照：只允许位于回合之间，不参与 input/assistant/callIndex 判定，
      // 也不打开 / 关闭 turn。
      requireBetweenTurns("SETTINGS");
      return;
    }
    if (payload instanceof NativeCompactionPayload) {
      // 压缩区间之外的 NATIVE_COMPACTION 是透明审计事实；普通模型 Turn 内也保持原有透明语义。
      return;
    }
    if (payload instanceof StopPayload) {
      // STOP 是纯控制停止边界：只位于回合之间，不打开/关闭 Turn，也不改变通知输入水位或续写锚点归约状态。
      requireBetweenTurns("STOP");
      return;
    }
    if (payload instanceof NativeLaunchPayload || payload instanceof NativeTerminalPayload) {
      // 原生启动/终止事实是回合间的独立控制与回执锚点，不打开也不关闭模型 Turn。
      requireBetweenTurns(payload.type().name());
      return;
    }
    if (payload instanceof TurnStartPayload start) {
      openTurn(entry, start);
      return;
    }
    if (payload instanceof CompactionPayload) {
      throw new IllegalArgumentException(
          "COMPACTION result must be inside an open COMPACTION_START");
    }
    if (openTurnStart == null) {
      throw new IllegalArgumentException(
          payload.type() + " entry must be inside an open TURN_START");
    }
    if (payload instanceof ModelAttemptFailurePayload failure) {
      visitModelAttemptFailure(failure);
      return;
    }
    if (payload instanceof TurnEndPayload end) {
      closeTurn(end);
      return;
    }
    if (payload instanceof MessagePayload message) {
      visitMessage(entry, message);
      return;
    }
    if (payload instanceof CustomMessagePayload custom) {
      visitCustomMessage(custom);
      return;
    }
    visitAssistantResult(entry);
  }

  private void openCompaction(Entry entry, CompactionStartPayload start) {
    if (openTurnStart != null) {
      throw new IllegalArgumentException("COMPACTION_START must not open inside an open turn");
    }
    if (openCompactionStart != null) {
      throw new IllegalArgumentException(
          "COMPACTION_START must not open while a previous compaction is open");
    }
    openCompactionStart = entry;
    openCompactionMode = start.compaction().mode();
    compactionSummarySeen = false;
    nativeCompactionResultSeen = false;
  }

  private void visitInsideCompaction(EntryPayload payload) {
    if (payload instanceof CompactionPayload) {
      if (openCompactionMode != CompactionMode.SUMMARY) {
        throw new IllegalArgumentException(
            "native compaction coordination must not contain a COMPACTION summary");
      }
      visitCompactionSpanResult();
      compactionSummarySeen = true;
      return;
    }
    if (payload instanceof NativeCompactionPayload) {
      if (openCompactionMode != CompactionMode.NATIVE) {
        throw new IllegalArgumentException(
            "summary compaction coordination must not contain a NATIVE_COMPACTION result");
      }
      visitCompactionSpanResult();
      nativeCompactionResultSeen = true;
      return;
    }
    if (payload instanceof AssistantErrorPayload) {
      visitCompactionSpanResult();
      return;
    }
    throw new IllegalArgumentException(
        payload.type() + " entry must not appear inside an open COMPACTION_START");
  }

  private void visitCompactionSpanResult() {
    if (compactionSummarySeen || nativeCompactionResultSeen) {
      throw new IllegalArgumentException("compaction result must not repeat");
    }
  }

  private void closeCompaction(CompactionEndPayload end) {
    if (openCompactionStart == null
        || !end.compactionStartEntryId().equals(openCompactionStart.id())) {
      throw new IllegalArgumentException(
          "COMPACTION_END must reference its open COMPACTION_START entry id");
    }
    if (end.outcome() == TurnEndOutcome.COMPLETED) {
      boolean resultPresent =
          openCompactionMode == CompactionMode.NATIVE
              ? nativeCompactionResultSeen
              : compactionSummarySeen;
      if (!resultPresent) {
        throw new IllegalArgumentException(
            "completed compaction coordination requires a matching result entry");
      }
      boolean expectedContinue =
          openCompactionMode == CompactionMode.SUMMARY
              && ((CompactionStartPayload) openCompactionStart.payload()).compaction().trigger()
                  != CompactionTrigger.USER_REQUEST;
      if (end.continueModel() != expectedContinue) {
        throw new IllegalArgumentException(
            "completed compaction coordination has incompatible continueModel for mode and trigger");
      }
    }
    openCompactionStart = null;
  }

  /** 回合之间的控制节点（SYSTEM / SETTINGS / STOP）不得出现在未关闭的 TURN_START 内。 */
  private void requireBetweenTurns(String entryType) {
    if (openTurnStart != null || openCompactionStart != null) {
      throw new IllegalArgumentException(
          entryType + " entry must not appear inside an open turn or compaction");
    }
  }

  private void openTurn(Entry entry, TurnStartPayload start) {
    if (openTurnStart != null || openCompactionStart != null) {
      throw new IllegalArgumentException(
          "TURN_START must not open while a previous turn or compaction is open");
    }
    openTurnStart = entry;
    openReason = start.reason();
    requireCompactionBranchInstructionOrder();
    inputSeen = openReason == TurnStartReason.INPUT && pendingNotificationInput;
    if (openReason == TurnStartReason.INPUT) {
      // 回合之间的通知由紧随其后的 INPUT 接纳；CONTINUATION / COMPACTION 都不消费它。
      pendingNotificationInput = false;
    }
    assistantSeen = false;
    assistantResultEntry = null;
    toolCalls = null;
    expectedCallIndex = 0;
    expectedModelAttemptFailure = 0;
  }

  /** 当前未关闭 Turn 的归约事实；没有未关闭 Turn 时返回 null。 */
  OpenTurn openTurn() {
    return openTurnStart == null
        ? null
        : new OpenTurn(
            openTurnStart,
            assistantResultEntry,
            toolCalls == null ? List.of() : toolCalls,
            expectedCallIndex,
            inputSeen);
  }

  /** COMPACTION branch：内部指令必须恰在首轮 INPUT 出现一次，续轮必须已见过它。 */
  private void requireCompactionBranchInstructionOrder() {
    if (openReason == TurnStartReason.COMPACTION_BRANCH_INPUT) {
      if (compactionBranchInstructionSeen) {
        throw new IllegalArgumentException(
            "COMPACTION branch input instruction must occur exactly once");
      }
    } else if (openReason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION
        && !compactionBranchInstructionSeen) {
      throw new IllegalArgumentException(
          "COMPACTION branch continuation requires its internal instruction");
    }
  }

  private void visitModelAttemptFailure(ModelAttemptFailurePayload failure) {
    if (assistantSeen) {
      throw new IllegalArgumentException(
          "model attempt failures must precede the assistant result");
    }
    requireInput("a model attempt failure");
    int expectedAttempt = Math.addExact(expectedModelAttemptFailure, 1);
    if (failure.attempt().attempt() != expectedAttempt) {
      throw new IllegalArgumentException(
          "model attempt failures must be a strict prefix from 1, expected " + expectedAttempt);
    }
    expectedModelAttemptFailure = expectedAttempt;
  }

  private void closeTurn(TurnEndPayload end) {
    if (!end.turnStartEntryId().equals(openTurnStart.id())) {
      throw new IllegalArgumentException("TURN_END must reference its open TURN_START entry id");
    }
    switch (end.outcome()) {
      case COMPLETED -> requireCompletedOutcome(end);
      case FAILED -> requireFailedOutcome(end);
      case STOPPED -> requireStoppedOutcome();
      case CANCELLED -> {
        // history cut 可在任意 open phase 关闭。
      }
    }
    openTurnStart = null;
  }

  private void requireCompletedOutcome(TurnEndPayload end) {
    requireAssistantMessage("completed");
    requireInput("a completed turn");
    requireCompleteToolResults("completed");
  }

  private void requireFailedOutcome(TurnEndPayload end) {
    requireInput("a failed turn");
    if (end.reason() == TurnEndReason.OUTPUT_TRUNCATED
        || end.reason() == TurnEndReason.CONTENT_FILTERED) {
      requireTruncatedOutcome(end.reason());
    } else if (!(assistantResultEntry != null
        && assistantResultEntry.payload() instanceof AssistantErrorPayload)) {
      throw new IllegalArgumentException("failed turns require an ASSISTANT_ERROR result");
    }
  }

  /**
   * 截断/过滤的 failed turn 以 ASSISTANT MESSAGE 结果结束：保留 partial 内容与 generation metadata，且必须与 reason 匹配
   * （LENGTH->OUTPUT_TRUNCATED、FILTERED->CONTENT_FILTERED）并零 tool call。
   */
  private void requireTruncatedOutcome(TurnEndReason reason) {
    if (!(assistantResultEntry != null
        && assistantResultEntry.payload() instanceof MessagePayload message)) {
      throw new IllegalArgumentException(
          "truncated or filtered turns require an ASSISTANT MESSAGE result");
    }
    if (message.assistantMetadata() == null
        || message.assistantMetadata().stopReason() != expectedStopReason(reason)) {
      throw new IllegalArgumentException(
          "truncated or filtered turns require a matching assistant stop reason");
    }
    for (AgentMessageContent content : message.message().contents()) {
      if (content instanceof ToolCallMessageContent) {
        throw new IllegalArgumentException(
            "truncated or filtered turns must not contain tool calls");
      }
    }
  }

  private void requireStoppedOutcome() {
    if (assistantResultEntry == null) {
      throw new IllegalArgumentException(
          "stopped turns require a stop barrier or assistant result");
    }
    requireCompleteToolResults("stopped");
  }

  private void visitMessage(Entry entry, MessagePayload message) {
    AgentMessageRole role = message.message().role();
    if (!assistantSeen) {
      if (role == AgentMessageRole.USER) {
        visitUserMessage();
        return;
      }
      if (role == AgentMessageRole.TOOL) {
        throw new IllegalArgumentException(
            "tool results require an assistant message with tool calls");
      }
      recordAssistantResult(entry, message);
      return;
    }
    if (role == AgentMessageRole.USER) {
      throw new IllegalArgumentException("user messages must not follow an assistant result");
    }
    if (role == AgentMessageRole.ASSISTANT) {
      throw new IllegalArgumentException("assistant result must not repeat");
    }
    validateToolResult(message);
    if (isCompactionBranchTurn(openReason)) {
      requireCompactionToolError(message);
    }
  }

  /** 回合的 input 段：USER 消息。COMPACTION 及其 branch、CONTINUATION 都不消费外部输入。 */
  private void visitUserMessage() {
    if (isCompactionBranchTurn(openReason)) {
      throw new IllegalArgumentException(
          "COMPACTION branches must not consume external USER messages");
    }
    if (openReason == TurnStartReason.CONTINUATION) {
      throw new IllegalArgumentException("continuation turns must not consume USER messages");
    }
    inputSeen = true;
  }

  /** ASSISTANT：本 turn 唯一的 assistant result；它冻结后续 tool result 必须匹配的 tool call 顺序。 */
  private void recordAssistantResult(Entry entry, MessagePayload message) {
    assistantSeen = true;
    assistantResultEntry = entry;
    requireInput("an assistant result");
    toolCalls = new ArrayList<>();
    for (AgentMessageContent content : message.message().contents()) {
      if (content instanceof ToolCallMessageContent call) {
        toolCalls.add(call);
      }
    }
  }

  private void visitCustomMessage(CustomMessagePayload custom) {
    if (assistantSeen) {
      throw new IllegalArgumentException("custom messages must not follow an assistant result");
    }
    if (openReason == TurnStartReason.COMPACTION_BRANCH_INPUT) {
      if (compactionBranchInstructionSeen || !isCompactionInstruction(custom)) {
        throw new IllegalArgumentException(
            "COMPACTION branch input must be its fixed internal instruction");
      }
      compactionBranchInstructionSeen = true;
      inputSeen = true;
      return;
    }
    if (openReason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION) {
      throw new IllegalArgumentException(
          "COMPACTION branch continuations must not consume custom messages");
    }
    if (openReason == TurnStartReason.CONTINUATION) {
      throw new IllegalArgumentException("continuation turns must not consume custom messages");
    }
    inputSeen = true;
  }

  /** ASSISTANT_ERROR / ASSISTANT_ABORTED：本 turn 唯一的 assistant result。 */
  private void visitAssistantResult(Entry entry) {
    if (assistantSeen) {
      throw new IllegalArgumentException("assistant result must not repeat");
    }
    assistantSeen = true;
    assistantResultEntry = entry;
    requireInput("an assistant result");
  }

  /**
   * NOTIFICATION 的系统通知只能位于回合之间，或 INPUT 输入段（assistant 结果之前）；它计入 INPUT 输入，从而支持 notification-only 规划，
   * 但绝不插入未闭合的 tool-call/result 中间，也不出现在 COMPACTION / CONTINUATION turn。
   */
  private void visitNotification() {
    if (openTurnStart == null) {
      // 回合之间：独立系统通知历史节点，不打开 turn，也不偿还/清除 continuation obligation。它是待下一 INPUT 接纳的输入
      // （compaction 不消费它），因此紧随的 INPUT turn 无需再写消息即满足 input 前置。
      pendingNotificationInput = true;
      return;
    }
    if (openReason != TurnStartReason.INPUT) {
      throw new IllegalArgumentException(
          "notifications are only allowed between turns or in the input section of an INPUT turn");
    }
    if (assistantSeen) {
      throw new IllegalArgumentException("notifications must not follow an assistant result");
    }
    inputSeen = true;
  }

  private void requireInput(String context) {
    if ((openReason == TurnStartReason.INPUT
            || openReason == TurnStartReason.COMPACTION_BRANCH_INPUT)
        && !inputSeen) {
      throw new IllegalArgumentException(
          "input turns require a USER or CUSTOM message before " + context);
    }
  }

  private static boolean isCompactionBranchTurn(TurnStartReason reason) {
    return reason == TurnStartReason.COMPACTION_BRANCH_INPUT
        || reason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION;
  }

  private static boolean isCompactionInstruction(CustomMessagePayload custom) {
    if (custom.message().role() != AgentMessageRole.USER
        || custom.message().contents().size() != 1) {
      return false;
    }
    AgentMessageContent content = custom.message().contents().getFirst();
    return content instanceof TextMessageContent text
        && text.text().startsWith(CompactionBranchContract.INSTRUCTION_PREFIX);
  }

  private static void requireCompactionToolError(MessagePayload message) {
    ToolResultMetadata metadata = message.toolResultMetadata();
    ToolResultMessageContent result =
        (ToolResultMessageContent) message.message().contents().getFirst();
    if (metadata.status() != ToolResultStatus.FAILED
        || !result.error()
        || result.contents().size() != 1
        || !(result.contents().getFirst() instanceof TextMessageContent text)
        || !CompactionBranchContract.TOOL_ERROR.equals(text.text())) {
      throw new IllegalArgumentException(
          "COMPACTION branches only allow the fixed platform tool error result");
    }
  }

  private void requireAssistantMessage(String context) {
    if (!(assistantResultEntry != null
        && assistantResultEntry.payload() instanceof MessagePayload)) {
      throw new IllegalArgumentException(context + " turns require an ASSISTANT MESSAGE result");
    }
  }

  private static GenerationStopReason expectedStopReason(TurnEndReason reason) {
    return switch (reason) {
      case OUTPUT_TRUNCATED -> GenerationStopReason.LENGTH;
      case CONTENT_FILTERED -> GenerationStopReason.FILTERED;
      default -> throw new IllegalArgumentException("unexpected failed turn reason " + reason);
    };
  }

  private void requireCompleteToolResults(String context) {
    if (toolCalls != null && expectedCallIndex < toolCalls.size()) {
      throw new IllegalArgumentException(context + " turns require all ordered tool results");
    }
  }

  private void validateToolResult(MessagePayload message) {
    if (toolCalls == null || toolCalls.isEmpty()) {
      throw new IllegalArgumentException(
          "tool results require an assistant message with tool calls");
    }
    ToolResultMetadata metadata = message.toolResultMetadata();
    if (metadata.callIndex() != expectedCallIndex) {
      throw new IllegalArgumentException(
          "tool result callIndex must be a strict prefix from 0, expected " + expectedCallIndex);
    }
    if (metadata.callIndex() >= toolCalls.size()) {
      throw new IllegalArgumentException("tool result callIndex exceeds the assistant tool calls");
    }
    ToolCallMessageContent call = toolCalls.get(metadata.callIndex());
    ToolResultMessageContent result =
        (ToolResultMessageContent) message.message().contents().get(0);
    if (!result.toolCallId().equals(call.toolCallId())) {
      throw new IllegalArgumentException(
          "tool result toolCallId must match the assistant tool call");
    }
    if (!metadata.assistantEntryId().equals(assistantResultEntry.id())) {
      throw new IllegalArgumentException(
          "tool result assistantEntryId must match its assistant entry");
    }
    if (!result.toolName().equals(call.toolName())) {
      throw new IllegalArgumentException("tool result toolName must match the assistant tool call");
    }
    expectedCallIndex++;
  }
}
