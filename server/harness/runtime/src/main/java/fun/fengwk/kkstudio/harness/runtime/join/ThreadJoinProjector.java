package fun.fengwk.kkstudio.harness.runtime.join;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 无状态的只读 ThreadJoin 结果凭据投影器。
 *
 * <p>未匹配的 join 返回 {@link Optional#empty()}； 已匹配的 join 以其冻结的 {@code terminalEntryId} 为界，通过 store 加载
 * root-to-head 历史路径， 定位源命令的 {@code appliedEntryId}，并仅对该切片范围内的条目推导终态与报告：
 *
 * <ul>
 *   <li>源命令在执行前被取消（{@code cancelledAt != null} 且 {@code appliedEntryId == null}）投影为 {@link
 *       ThreadJoinOutcome#CANCELLED}，且不包含旧的助手文本；
 *   <li>源命令未被执行（无 {@code appliedEntryId} 且未被取消）或其应用的 turnStart 不在 head 路径上属于不变量破损，抛出 {@link
 *       IllegalStateException}；
 *   <li>正常完成投影为 {@link ThreadJoinOutcome#COMPLETED} 与冻结的 {@code finalAnswerEntryId} 对应的 assistant
 *       文本（最终答复为空即回退占位，绝不借用更早的助手文本）；
 *   <li>失败投影为 {@link ThreadJoinOutcome#ERROR}，分离 error 与 partialResult；
 *   <li>用户停止或取消投影为 {@link ThreadJoinOutcome#CANCELLED}，保留 partialResult 与取消说明。
 * </ul>
 */
public final class ThreadJoinProjector {

  public static final ThreadJoinProjector INSTANCE = new ThreadJoinProjector();

  /**
   * 将一个已匹配的 ThreadJoin 投影为只读的 {@link ThreadJoinReceipt}。
   *
   * @param tx 当前持久化事务句柄，不能为 null
   * @param join 待投影的 join aggregate，不能为 null
   * @return 若 join 尚未匹配返回 empty，否则返回计算出的固定结果凭据
   */
  public Optional<ThreadJoinReceipt> project(HarnessStore.Transaction tx, ThreadJoin join) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(join, "join");
    if (!join.matched()) {
      return Optional.empty();
    }
    ThreadCommand sourceCommand = requireSourceCommand(tx, join);
    UUID appliedStart = sourceCommand.appliedEntryId();
    if (appliedStart == null) {
      return Optional.of(cancelledBeforeExecution(join, sourceCommand));
    }
    EntryPath path = requireTerminalPath(tx, join, appliedStart);
    if (path.head().payload() instanceof StopPayload stop) {
      return Optional.of(toStopReceipt(join, path, appliedStart, stop));
    }
    if (path.head().payload() instanceof CompactionEndPayload end) {
      return Optional.of(toReceipt(join, path, appliedStart, end.outcome(), end.reason()));
    }
    if (path.head().payload() instanceof NativeTerminalPayload terminal) {
      return Optional.of(toNativeTerminalReceipt(join, terminal));
    }
    TurnEndPayload end = requireTurnEnd(join, path);
    return Optional.of(toReceipt(join, path, appliedStart, end.outcome(), end.reason()));
  }

  /** join 冻结的源命令：缺失即分支损坏，绝不返回空回执。 */
  private static ThreadCommand requireSourceCommand(HarnessStore.Transaction tx, ThreadJoin join) {
    return tx.commands()
        .find(join.childThreadId(), join.sourceCommandSequence())
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "source command sequence "
                        + join.sourceCommandSequence()
                        + " not found for child thread "
                        + join.childThreadId()));
  }

  /** 源命令已被取消、从未开始执行：回执只说明取消，不带报告与部分结果。 */
  private static ThreadJoinReceipt cancelledBeforeExecution(
      ThreadJoin join, ThreadCommand sourceCommand) {
    if (sourceCommand.cancelledAt() == null) {
      throw new IllegalStateException(
          "matched join source command sequence "
              + join.sourceCommandSequence()
              + " on child thread "
              + join.childThreadId()
              + " has no appliedEntryId and is not cancelled");
    }
    return new ThreadJoinReceipt(
        join.invocationId(),
        join.childThreadId(),
        ThreadJoinOutcome.CANCELLED,
        null,
        null,
        "Cancelled before execution.");
  }

  /** 终态路径必须仍包含源命令落地的 TURN_START。 */
  private static EntryPath requireTerminalPath(
      HarnessStore.Transaction tx, ThreadJoin join, UUID appliedStart) {
    EntryPath path = tx.entries().loadPath(join.terminalEntryId());
    if (indexOf(path, appliedStart) < 0) {
      throw new IllegalStateException(
          "applied turn start entry "
              + appliedStart
              + " not found on terminal path "
              + join.terminalEntryId()
              + " for child thread "
              + join.childThreadId());
    }
    return path;
  }

  private static TurnEndPayload requireTurnEnd(ThreadJoin join, EntryPath path) {
    if (!(path.head().payload() instanceof TurnEndPayload end)) {
      throw new IllegalStateException(
          "result head entry " + join.terminalEntryId() + " is not a TurnEndPayload");
    }
    return end;
  }

  /** 纯控制停止边界没有 TURN_END：按 CANCELLED 投影边界前的部分结果与停止原因。 */
  private static ThreadJoinReceipt toStopReceipt(
      ThreadJoin join, EntryPath path, UUID appliedStart, StopPayload stop) {
    int startIndex = indexOf(path, appliedStart);
    String lastErrorText = extractLastErrorText(path, startIndex);
    String fallback =
        stop.reason() == TurnEndReason.ACCESS_REVOKED ? "Access revoked." : "Cancelled by user.";
    return new ThreadJoinReceipt(
        join.invocationId(),
        join.childThreadId(),
        ThreadJoinOutcome.CANCELLED,
        null,
        extractLastAssistantText(path, startIndex),
        lastErrorText != null ? lastErrorText : fallback);
  }

  private static ThreadJoinReceipt toNativeTerminalReceipt(
      ThreadJoin join, NativeTerminalPayload terminal) {
    return switch (terminal.status()) {
      case FAILED -> new ThreadJoinReceipt(
          join.invocationId(),
          join.childThreadId(),
          ThreadJoinOutcome.ERROR,
          null,
          null,
          terminal.error().message());
      case CANCELLED -> new ThreadJoinReceipt(
          join.invocationId(),
          join.childThreadId(),
          ThreadJoinOutcome.CANCELLED,
          null,
          null,
          "Cancelled before completion.");
      case SUCCEEDED -> new ThreadJoinReceipt(
          join.invocationId(), join.childThreadId(), ThreadJoinOutcome.COMPLETED, null, null, null);
    };
  }

  /** 按已冻结的回合或压缩结束结论投影固定结果：COMPLETED 只取最终回答，其余带部分结果与错误说明。 */
  private static ThreadJoinReceipt toReceipt(
      ThreadJoin join,
      EntryPath path,
      UUID appliedStart,
      TurnEndOutcome outcome,
      TurnEndReason reason) {
    int startIndex = indexOf(path, appliedStart);
    String lastAssistantText = extractLastAssistantText(path, startIndex);
    String lastErrorText = extractLastErrorText(path, startIndex);
    return switch (outcome) {
      case COMPLETED -> new ThreadJoinReceipt(
          join.invocationId(),
          join.childThreadId(),
          ThreadJoinOutcome.COMPLETED,
          extractFinalAnswerText(path, join.finalAnswerEntryId()),
          null,
          null);
      case FAILED -> new ThreadJoinReceipt(
          join.invocationId(),
          join.childThreadId(),
          ThreadJoinOutcome.ERROR,
          null,
          lastAssistantText,
          lastErrorText != null ? lastErrorText : "subagent turn failed: " + reason);
      case STOPPED -> new ThreadJoinReceipt(
          join.invocationId(),
          join.childThreadId(),
          ThreadJoinOutcome.CANCELLED,
          null,
          lastAssistantText,
          lastErrorText != null ? lastErrorText : "Cancelled by user.");
      case CANCELLED -> new ThreadJoinReceipt(
          join.invocationId(),
          join.childThreadId(),
          ThreadJoinOutcome.CANCELLED,
          null,
          lastAssistantText,
          lastErrorText != null ? lastErrorText : "Cancelled before completion.");
      default -> throw new IllegalStateException("unsupported end outcome: " + outcome);
    };
  }

  /**
   * 正常完成只读取 join 冻结的 {@code finalAnswerEntryId}：没有最终回答则返回 null；存在时必须是切片内的 ASSISTANT
   * MESSAGE，文本为空时保留空串，绝不借用更早的助手文本。
   */
  private static String extractFinalAnswerText(EntryPath path, UUID finalAnswerEntryId) {
    if (finalAnswerEntryId == null) {
      return null;
    }
    for (Entry entry : path.entries()) {
      if (entry.id().equals(finalAnswerEntryId)) {
        if (!(entry.payload() instanceof MessagePayload message)
            || message.message().role() != AgentMessageRole.ASSISTANT) {
          throw new IllegalStateException(
              "frozen final answer entry " + finalAnswerEntryId + " is not an ASSISTANT MESSAGE");
        }
        return extractMessageText(message.message());
      }
    }
    throw new IllegalStateException(
        "frozen final answer entry "
            + finalAnswerEntryId
            + " not found on terminal path "
            + path.head().id());
  }

  private static int indexOf(EntryPath path, UUID entryId) {
    List<Entry> entries = path.entries();
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(entryId)) {
        return i;
      }
    }
    return -1;
  }

  private static String extractLastAssistantText(EntryPath path, int startIndex) {
    List<Entry> entries = path.entries();
    String report = null;
    for (int i = startIndex; i < entries.size(); i++) {
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof MessagePayload message
          && message.message().role() == AgentMessageRole.ASSISTANT) {
        String text = extractMessageText(message.message());
        if (!text.isBlank()) {
          report = text;
        }
      } else if (payload instanceof AssistantAbortedPayload aborted) {
        String text = extractMessageText(aborted.message());
        if (!text.isBlank()) {
          report = text;
        }
      }
    }
    return report;
  }

  private static String extractLastErrorText(EntryPath path, int startIndex) {
    List<Entry> entries = path.entries();
    String error = null;
    for (int i = startIndex; i < entries.size(); i++) {
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof AssistantErrorPayload errorPayload) {
        String text = errorPayload.error().message();
        if (text != null && !text.isBlank()) {
          error = text;
        }
      }
    }
    return error;
  }

  private static String extractMessageText(AgentMessage message) {
    List<String> parts = new ArrayList<>();
    for (AgentMessageContent content : message.contents()) {
      if (content instanceof TextMessageContent text) {
        parts.add(text.text());
      } else if (content instanceof JsonMessageContent json) {
        parts.add(json.json());
      }
    }
    return String.join("", parts).trim();
  }
}
