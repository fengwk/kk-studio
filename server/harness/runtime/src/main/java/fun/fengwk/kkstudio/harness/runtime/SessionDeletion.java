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
import java.util.Optional;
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
      tx.entries().pruneBranchHistory(id, ordered);
    }
    if (!deleted.isEmpty()) {
      deleteEmptySessions(tx, scope.deletedSessionIds(), releaseRefs);
    }
  }

  /** 删除闭包：Driver 私有行必须由显式生命周期在 Thread 行之前清理。 */
  static void delete(
      HarnessStore.Transaction tx,
      List<Long> sessionIds,
      Consumer<List<Long>> deleteRelations,
      Consumer<List<Long>> releaseRefs,
      DriverThreadDeletion driverDeletion,
      DriverRegistry drivers) {
    LockedScope scope = lockSettledScope(tx, sessionIds, drivers);
    checkAndDelete(tx, scope, deleteRelations, releaseRefs, driverDeletion);
  }

  static void checkAndDelete(
      HarnessStore.Transaction tx,
      LockedScope scope,
      Consumer<List<Long>> deleteRelations,
      Consumer<List<Long>> releaseRefs,
      DriverThreadDeletion driverDeletion) {
    deleteRelations.accept(scope.sessions());
    deleteThreadsDeep(tx, scope.threads(), driverDeletion);
    deleteEmptySessions(tx, scope.sessions(), releaseRefs);
  }

  private static void deleteEmptySessions(
      HarnessStore.Transaction tx, List<Long> sessions, Consumer<List<Long>> releaseRefs) {
    releaseRefs.accept(sessions);
    for (Long sessionId : sessions) {
      tx.entries().delete(sessionId);
      tx.sessions().delete(sessionId);
    }
  }

  record LockedScope(List<Long> sessions, List<Long> threads) {}

  static LockedScope lockSettledScope(
      HarnessStore.Transaction tx, List<Long> sessionIds, DriverRegistry drivers) {
    DeletionScope scope = discoverScope(tx, sessionIds);
    for (Long root : scope.roots()) {
      tx.threads().lockTree(root);
    }
    List<Long> presentSessions = new ArrayList<>(scope.sessions().size());
    for (Long sessionId : scope.sessions()) {
      if (tx.sessions().lockForUpdate(sessionId).isPresent()) {
        presentSessions.add(sessionId);
      }
    }
    DeletionScope confirmed = discoverScope(tx, presentSessions);
    if (!scope.sessions().containsAll(confirmed.sessions())
        || !scope.roots().containsAll(confirmed.roots())) {
      throw new IllegalStateException(
          "harness execution tree changed while acquiring its deletion locks");
    }
    return new LockedScope(
        confirmed.sessions(), lockSettledThreads(tx, confirmed.threads(), drivers));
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

  private record DeletionScope(List<Long> sessions, Set<Long> threads, List<Long> roots) {}

  /** 以 Session 为单位推进，以覆盖子 Session 中无父 root fork；锁前后各发现一次。 */
  private static DeletionScope discoverScope(
      HarnessStore.Transaction tx, List<Long> initialSessions) {
    Set<Long> sessions = new TreeSet<>();
    Set<Long> threads = new HashSet<>();
    List<Long> pending = new ArrayList<>(initialSessions);
    for (int index = 0; index < pending.size(); index++) {
      Long sessionId = pending.get(index);
      if (!sessions.add(sessionId)) {
        continue;
      }
      for (ThreadState thread : tx.threads().listBySession(sessionId)) {
        threads.add(thread.id());
        for (ThreadState child : tx.threads().listChildren(thread.id())) {
          if (!sessions.contains(child.sessionId())) {
            pending.add(child.sessionId());
          }
        }
      }
    }
    List<Long> roots =
        threads.stream()
            .map(id -> tx.threads().find(id))
            .flatMap(Optional::stream)
            .map(ThreadState::rootThreadId)
            .distinct()
            .sorted()
            .toList();
    return new DeletionScope(List.copyOf(sessions), Set.copyOf(threads), roots);
  }
}
