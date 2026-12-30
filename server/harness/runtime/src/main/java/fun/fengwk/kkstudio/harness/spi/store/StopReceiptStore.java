package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Stop 回执聚合的事务内视图。
 *
 * <p>回执身份 {@code (threadId, stopRequestId)} 不可重用；一次 Stop 的完整范围由 {@code (rootThreadId,
 * rootStopRequestId)} 标识。
 */
public interface StopReceiptStore {

  /** 持久保存一次 Stop 的完整回执集合；每条回执的 Thread 必须已锁定。 */
  void insertReceipts(
      Long rootThreadId, UUID rootStopRequestId, List<StoppedThreadReceipt> receipts);

  /** 按 {@code (threadId, stopRequestId)} 读取单条回执。 */
  Optional<StoppedThreadReceipt> findReceipt(Long threadId, UUID stopRequestId);

  /** 按 {@code (threadId, stopBoundaryEntryId)} 精确读取单条回执；同一边界至多绑定一条回执。 */
  Optional<StoppedThreadReceipt> findByBoundary(Long threadId, Long stopBoundaryEntryId);

  /** 读取 Thread 自己的全部回执，按创建顺序。 */
  List<StoppedThreadReceipt> loadByThread(Long threadId);

  /** 读取一次 Stop 根对产生的完整回执集合，按 Thread 数字 ID 升序。 */
  List<StoppedThreadReceipt> loadByRootRequest(Long rootThreadId, UUID rootStopRequestId);
}
