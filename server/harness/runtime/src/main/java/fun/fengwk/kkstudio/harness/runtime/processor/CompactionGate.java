package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionHistory;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionPlanner;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * 压缩启动的判定：溢出失败在什么历史与 Thread 状态下允许启动一次自动压缩，以及压缩切分事实。
 *
 * <p>只读取 path、Thread 与当前模型的上下文窗口，不写任何 durable 状态；触发压缩的 Turn 写入由 {@link ThreadProcessor} 在同一事务内完成。
 */
final class CompactionGate {

  private final CompactionConfigProvider compactionConfigProvider;
  private final DriverRegistry driverRegistry;

  CompactionGate(CompactionConfigProvider compactionConfigProvider, DriverRegistry driverRegistry) {
    this.compactionConfigProvider =
        Objects.requireNonNull(compactionConfigProvider, "compactionConfigProvider");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
  }

  /**
   * 失败请求若由上下文溢出导致，返回启动一次 OVERFLOW 压缩所需的切分事实。
   *
   * <p>压缩后的重试再次溢出时不压缩，保留真实失败；返回 {@code null} 表示本次失败不触发压缩。
   */
  CompactionPreparation overflowRecovery(ThreadState thread, EntryPath path) {
    if (path.openTurnStart().isPresent() || !thread.constraints().allowAutoCompaction()) {
      return null;
    }
    CompactionHistory.ClosedTurn latest = CompactionHistory.latestClosedTurn(path);
    if (latest == null) {
      return null;
    }
    TurnStartPayload start = (TurnStartPayload) latest.start().payload();
    if (!thread.id().equals(start.ownerThreadId())) {
      return null;
    }
    OptionalInt contextWindow = currentContextWindow(start);
    if (contextWindow.isEmpty()) {
      return null;
    }
    Entry result = CompactionHistory.turnResultEntry(path, latest.start());
    if (!CompactionHistory.isContextWall(result, contextWindow.getAsInt())
        || CompactionHistory.isPostCompactionRetry(
            path, CompactionHistory.previousClosedTurn(path, latest))) {
      return null;
    }
    return preparation(path, CompactionTrigger.OVERFLOW, contextWindow.getAsInt());
  }

  private OptionalInt currentContextWindow(TurnStartPayload start) {
    if (start.identity() == null) {
      return OptionalInt.empty();
    }
    return driverRegistry
        .of(start.identity())
        .contextWindow(start.identity().agent(), start.settings().execution());
  }

  CompactionPreparation preparation(EntryPath path, CompactionTrigger trigger, int contextWindow) {
    return new CompactionPlanner(compactionConfigProvider.compactionConfig())
        .prepare(path, trigger, contextWindow)
        .orElse(null);
  }
}
