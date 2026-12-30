package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 命令接受与子代理任务共用的执行树锁阶梯：Tree Advisory Lock → Session (KEY SHARE) → Thread (FOR UPDATE)。
 *
 * <p>先锁定整棵树，再在锁内确定祖先链并按 数字 ID 排序后逐级加锁；目标 Thread 不存在时只锁树并返回空表。
 */
final class ThreadTreeLocking {

  private ThreadTreeLocking() {}

  /** 锁定 {@code threadId} 所在的整棵树、祖先链 Session 与 Thread，返回按 id 索引的已锁定行。 */
  static Map<Long, ThreadState> lockTreeAndAncestors(HarnessStore.Transaction tx, Long threadId) {
    ThreadState anchor = tx.threads().find(threadId).orElse(null);
    tx.threads().lockTree(anchor == null ? threadId : anchor.rootThreadId());
    if (anchor == null) {
      return Map.of();
    }
    List<Long> chain = tx.threads().findAncestorChain(threadId);
    chain.stream()
        .map(id -> tx.threads().find(id).orElseThrow().sessionId())
        .distinct()
        .sorted()
        .forEach(sessionId -> tx.sessions().lockForKeyShare(sessionId).orElseThrow());
    Map<Long, ThreadState> locked = new HashMap<>();
    for (Long id : chain.stream().sorted().toList()) {
      locked.put(id, tx.threads().lock(id).orElseThrow());
    }
    return locked;
  }
}
