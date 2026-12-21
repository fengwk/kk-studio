package fun.fengwk.kkstudio.harness.api.history;

import java.util.Objects;

/** 测试内存存储与 SQL 路径计数的参考累加。 */
public final class EntryPathTestMetrics {
  private EntryPathTestMetrics() {}

  /** 按路径上的 Entry 累加计数。 */
  public static EntryPathMetrics from(Iterable<Entry> entries) {
    Objects.requireNonNull(entries, "entries");
    int turns = 0;
    int toolCalls = 0;
    for (Entry entry : entries) {
      EntryPathMetrics increment = EntryPathMetrics.increment(entry);
      turns += increment.turnCount();
      toolCalls += increment.toolCallCount();
    }
    return new EntryPathMetrics(turns, toolCalls);
  }
}
