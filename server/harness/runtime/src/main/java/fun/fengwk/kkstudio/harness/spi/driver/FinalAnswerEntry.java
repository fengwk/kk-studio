package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 关闭 Turn 的最终回答判定：只有正常完成且无 continueModel 义务时才可能产生最终回答。
 *
 * <p>{@link #resolve} 是紧邻 TURN_END 的 ASSISTANT 消息规则；{@link #resolveWithToolTail} 供在助手结果后写入自有工具尾部的
 * Driver 使用：只接受属于该 ASSISTANT 的 TOOL 结果尾部且助手本身带有文本回答，不读取 rendererKey 或 Driver 名。普通模型终态物化 （{@code
 * ModelOutcomeAppender}）与退出补结算（{@code ExecutionExitLedger}）共用同一规则。
 */
public final class FinalAnswerEntry {

  private FinalAnswerEntry() {}

  /** 默认紧邻规则：仅当 {@code turnEntries}（TURN_START 之后、TURN_END 之前）的最后一条是 ASSISTANT 消息时返回其 id。 */
  public static UUID resolve(
      TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries) {
    if (!isAnswerEligible(outcome, continueModel, turnEntries)) {
      return null;
    }
    return assistantId(turnEntries.getLast());
  }

  /**
   * 带工具尾部规则：定位回合内 ASSISTANT 结果，要求其后的条目全部是该 ASSISTANT 自己的 TOOL 结果，且助手带有非空文本回答。
   * 仅有工具输出、工具结果属于其它助手或夹有非工具条目时不产生最终回答。
   */
  public static UUID resolveWithToolTail(
      TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries) {
    if (!isAnswerEligible(outcome, continueModel, turnEntries)) {
      return null;
    }
    int assistantIndex = -1;
    for (int i = turnEntries.size() - 1; i >= 0; i--) {
      if (assistantId(turnEntries.get(i)) != null) {
        assistantIndex = i;
        break;
      }
    }
    if (assistantIndex < 0) {
      return null;
    }
    Entry assistantEntry = turnEntries.get(assistantIndex);
    MessagePayload assistantMessage = (MessagePayload) assistantEntry.payload();
    if (!hasAnswerText(assistantMessage)) {
      return null;
    }
    for (int i = assistantIndex + 1; i < turnEntries.size(); i++) {
      if (!isOwnedToolResult(turnEntries.get(i), assistantEntry.id())) {
        return null;
      }
    }
    return assistantEntry.id();
  }

  private static boolean isAnswerEligible(
      TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries) {
    Objects.requireNonNull(outcome, "outcome");
    Objects.requireNonNull(turnEntries, "turnEntries");
    return outcome == TurnEndOutcome.COMPLETED && !continueModel && !turnEntries.isEmpty();
  }

  private static UUID assistantId(Entry entry) {
    if (entry.payload() instanceof MessagePayload message
        && message.message().role() == AgentMessageRole.ASSISTANT) {
      return entry.id();
    }
    return null;
  }

  private static boolean isOwnedToolResult(Entry entry, UUID assistantEntryId) {
    if (!(entry.payload() instanceof MessagePayload message)
        || message.message().role() != AgentMessageRole.TOOL) {
      return false;
    }
    ToolResultMetadata metadata = message.toolResultMetadata();
    return metadata != null && assistantEntryId.equals(metadata.assistantEntryId());
  }

  private static boolean hasAnswerText(MessagePayload message) {
    for (AgentMessageContent content : message.message().contents()) {
      if (content instanceof TextMessageContent text && !text.text().isBlank()) {
        return true;
      }
      if (content instanceof JsonMessageContent json && !json.json().isBlank()) {
        return true;
      }
    }
    return false;
  }
}
