package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;

import java.util.Objects;

/**
 * 一条 root-to-head 路径的精确计数。
 *
 * <p>{@code INPUT} 与 {@code CONTINUATION} 计入轮次，{@code COMPACTION} 与 {@code STOP} 不计；工具调用只计 {@code
 * ASSISTANT MESSAGE} 中的 {@link ToolCallMessageContent}。
 */
public record EntryPathMetrics(int turnCount, int toolCallCount) {

  public EntryPathMetrics {
    if (turnCount < 0 || toolCallCount < 0) {
      throw new IllegalArgumentException("path metrics must be non-negative");
    }
  }

  /** 按路径上的 Entry 累加计数。 */
  public static EntryPathMetrics from(Iterable<Entry> entries) {
    Objects.requireNonNull(entries, "entries");
    int turns = 0;
    int toolCalls = 0;
    for (Entry entry : entries) {
      EntryPathMetrics increment = increment(entry);
      turns += increment.turnCount();
      toolCalls += increment.toolCallCount();
    }
    return new EntryPathMetrics(turns, toolCalls);
  }

  /** 单条 Entry 对路径计数的增量。 */
  public static EntryPathMetrics increment(Entry entry) {
    Objects.requireNonNull(entry, "entry");
    int turns =
        entry.payload() instanceof TurnStartPayload start
                && (start.reason() == TurnStartReason.INPUT
                    || start.reason() == TurnStartReason.CONTINUATION)
            ? 1
            : 0;
    int toolCalls = 0;
    if (entry.payload() instanceof MessagePayload message
        && message.message().role() == AgentMessageRole.ASSISTANT) {
      for (var content : message.message().contents()) {
        if (content instanceof ToolCallMessageContent) {
          toolCalls++;
        }
      }
    }
    return new EntryPathMetrics(turns, toolCalls);
  }
}
