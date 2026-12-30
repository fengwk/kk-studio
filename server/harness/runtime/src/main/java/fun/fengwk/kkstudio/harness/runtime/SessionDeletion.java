package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.BranchDeletionScope;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadInputDemand;
import fun.fengwk.kkstudio.harness.spi.store.DriverThreadDeletion;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** 会话删除闭包与规范锁序；产品清理回调与 Driver 生命周期在同一事务内执行。 */
final class SessionDeletion {
  private SessionDeletion() {}

  static void deleteBranch(
      HarnessStore.Transaction tx,
      Long sessionId,
      Long threadId,
      Consumer<BranchDeletionScope> beforeDelete,
      Consumer<List<Long>> releaseRefs,
      DriverRegistry drivers) {
    // 仅沿不可变执行根发现内部子树，绝不沿 Session 扩展到独立的公开根。
    tx.threads().lockTree(threadId);
    var tree = tx.threads().listByRoot(threadId);
    var selected =
        tree.stream()
            .filter(
                t ->
                    t.id().equals(threadId)
                        && t.kind() == ThreadKind.USER
                        && t.sessionId().equals(sessionId))
            .findFirst()
            .orElseThrow(() -> DomainException.notFound("thread"));
    Set<Long> targets = new HashSet<>();
    var sessions = new TreeSet<Long>();
    for (var thread : tree) {
      targets.add(thread.id());
      sessions.add(thread.sessionId());
    }
    for (Long id : sessions) {
      tx.sessions().lockForUpdate(id).orElseThrow(() -> DomainException.notFound("session"));
    }
    var confirmed = tx.threads().listByRoot(threadId);
    if (confirmed.size() != targets.size()
        || confirmed.stream().anyMatch(t -> !targets.contains(t.id()))) {
      throw new IllegalStateException(
          "harness execution tree changed while acquiring its deletion locks");
    }
    var ordered = lockSettledThreads(tx, targets, drivers);
    var root = tx.threads().find(selected.id()).orElseThrow();
    var deleted = new ArrayList<Long>();
    // 等待 Session 锁期间其他根可能已创建或删除，必须在锁内重新判定。
    for (Long id : sessions) {
      if (tx.threads().listBySession(id).stream().allMatch(t -> targets.contains(t.id()))) {
        deleted.add(id);
      }
    }
    tx.threads().prepareBranchDeletion(root);
    var scope =
        new BranchDeletionScope(
            sessionId,
            threadId,
            tx.sessions().find(sessionId).orElseThrow().name(),
            root.name(),
            List.copyOf(deleted),
            ordered);
    beforeDelete.accept(scope);
    deleteThreadsDeep(tx, ordered, drivers);
    sessions.removeAll(deleted);
    for (Long id : sessions) {
      tx.entries().pruneBranchHistory(id);
    }
    if (!deleted.isEmpty()) {
      deleteEmptySessions(tx, scope.deletedSessionIds(), releaseRefs);
    }
  }

  private static void deleteEmptySessions(
      HarnessStore.Transaction tx, List<Long> sessions, Consumer<List<Long>> releaseRefs) {
    releaseRefs.accept(sessions);
    for (Long sessionId : sessions) {
      tx.entries().delete(sessionId);
      tx.sessions().delete(sessionId);
    }
  }

  private static List<Long> lockSettledThreads(
      HarnessStore.Transaction tx, Set<Long> threadIds, DriverRegistry drivers) {
    List<Long> ordered = threadIds.stream().sorted().toList();
    for (Long threadId : ordered) {
      tx.threads().lock(threadId).orElseThrow();
    }
    for (Long threadId : ordered) {
      ThreadState thread = tx.threads().find(threadId).orElseThrow();
      if (thread.parentThreadId() != null && !threadIds.contains(thread.parentThreadId())) {
        throw new IllegalStateException(
            "cannot delete a child thread while its execution parent survives");
      }
      if (tx.threads().listChildren(threadId).stream()
          .anyMatch(child -> !threadIds.contains(child.id()))) {
        throw new IllegalStateException(
            "cannot delete a parent thread while its execution children survive");
      }
    }
    for (Long threadId : ordered) {
      ThreadState thread = tx.threads().find(threadId).orElseThrow();
      if (ExecutionExitLedger.hasAbandoned(tx, threadId)
          || !ExecutionActivity.read(tx, thread, drivers).converged()
          || !tx.commands().loadQueued(threadId).isEmpty()
          || ThreadInputDemand.hasUnconsumedNotification(tx, thread)
          || !tx.joins().loadIncomplete(threadId).isEmpty()) {
        throw DomainException.conflict(
            HarnessConflictReason.EXECUTION_NOT_SETTLED.name(),
            "execution is not settled: " + threadId);
      }
    }
    return ordered;
  }

  private static void deleteThreadsDeep(
      HarnessStore.Transaction tx, List<Long> ordered, DriverThreadDeletion driverDeletion) {
    if (ordered.isEmpty()) {
      return;
    }
    tx.joins().deleteForThreads(ordered);
    if (tx.threads().delete(ordered, driverDeletion) != ordered.size()) {
      throw new IllegalStateException("not all locked threads were deleted");
    }
  }
}
