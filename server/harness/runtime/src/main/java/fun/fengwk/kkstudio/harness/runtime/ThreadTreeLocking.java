package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 命令接受与子代理任务共用的执行树锁阶梯：Tree Advisory Lock → Session (KEY SHARE) → Thread (FOR UPDATE)。
 *
 * <p>先锁定整棵树，再在锁内确定祖先链并按 UuidOrder 排序后逐级加锁；目标 Thread 不存在时只锁树并返回空表。
 */
final class ThreadTreeLocking {

  private ThreadTreeLocking() {}

  /** 锁定 {@code threadId} 所在的整棵树、祖先链 Session 与 Thread，返回按 id 索引的已锁定行。 */
  static Map<UUID, ThreadState> lockTreeAndAncestors(HarnessStore.Transaction tx, UUID threadId) {
    ThreadState anchor = tx.threads().find(threadId).orElse(null);
    tx.threads().lockTree(anchor == null ? threadId : anchor.rootThreadId());
    if (anchor == null) {
      return Map.of();
    }
    List<UUID> chain = tx.threads().findAncestorChain(threadId);
    Set<UUID> sessionIds = new LinkedHashSet<>();
    for (UUID id : chain) {
      ThreadState state = findInChain(tx, id);
      sessionIds.add(state.sessionId());
    }
    for (UUID sessionId : sessionIds.stream().sorted(UuidOrder.COMPARATOR).toList()) {
      tx.sessions().lockForKeyShare(sessionId).orElseThrow();
    }
    Map<UUID, ThreadState> locked = new HashMap<>();
    for (UUID id : chain.stream().distinct().sorted(UuidOrder.COMPARATOR).toList()) {
      locked.put(id, tx.threads().lock(id).orElseThrow(() -> missingThread(id)));
    }
    return locked;
  }

  private static ThreadState findInChain(HarnessStore.Transaction tx, UUID id) {
    return tx.threads().find(id).orElseThrow(() -> missingThread(id));
  }

  private static DomainException missingThread(UUID id) {
    return DomainException.notFound("thread", "thread " + id + " does not exist");
  }
}
