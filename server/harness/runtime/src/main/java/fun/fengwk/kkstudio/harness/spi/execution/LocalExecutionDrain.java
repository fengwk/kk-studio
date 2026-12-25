package fun.fengwk.kkstudio.harness.spi.execution;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次有界等待的结果。
 *
 * @param unfinishedExecutionIds deadline 前仍未结束的本地执行，按执行标识排序
 * @param retainsJournalLock 已有执行的资源未释放或退出证明未落账，日志目录锁必须保留到 JVM 退出
 */
public record LocalExecutionDrain(List<UUID> unfinishedExecutionIds, boolean retainsJournalLock) {

  public LocalExecutionDrain {
    unfinishedExecutionIds =
        List.copyOf(Objects.requireNonNull(unfinishedExecutionIds, "unfinishedExecutionIds"));
  }

  /** 全部物理执行都已结束且退出证明已落账，可以释放日志目录锁。 */
  public boolean settled() {
    return unfinishedExecutionIds.isEmpty() && !retainsJournalLock;
  }
}
