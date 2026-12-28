package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.id.UuidOrder;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Serializes non-merge Thread writes with operation applicants on public Thread row locks before
 * checking occupancy. Call after product authorization locks (accounts, spaces, assets and session
 * placement) inside the same write transaction. Preserves the kernel Tree Advisory Lock → Thread
 * row lock order so Runtime and merge admission cannot invert locks. Fails closed if the
 * application composition does not supply a {@link ThreadOperationGuard} bean.
 */
@Component
public class ThreadOperationAdmission {
  private final JdbcClient jdbc;
  private final ObjectProvider<ThreadOperationGuard> guards;

  public ThreadOperationAdmission(JdbcClient jdbc, ObjectProvider<ThreadOperationGuard> guards) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.guards = Objects.requireNonNull(guards, "guards");
  }

  /** Locks the target Thread's tree guard and row, then rejects if it is occupied. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void requireFree(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    lockTreesAndCheck(List.of(threadId), guard());
  }

  /** Locks the session's public Threads in tree/row order and rejects occupied ones. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void requireFreeSession(UUID sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");
    ThreadOperationGuard guard = guard();
    List<UUID> publicRoots =
        jdbc.sql(
                """
                select id from harness_thread
                where session_id = :session and kind = 'USER' and parent_thread_id is null
                  and root_thread_id = id
                """)
            .param("session", sessionId)
            .query(UUID.class)
            .list();
    lockTreesAndCheck(publicRoots, guard);
  }

  private void lockTreesAndCheck(List<UUID> threadIds, ThreadOperationGuard guard) {
    if (threadIds.isEmpty()) {
      return;
    }
    List<UUID> treeRoots =
        jdbc.sql("select distinct root_thread_id from harness_thread where id in (:ids)")
            .param("ids", threadIds)
            .query(UUID.class)
            .list();
    treeRoots.stream().sorted(UuidOrder.COMPARATOR).forEach(this::lockTreeAdvisory);
    List<UUID> locked =
        jdbc.sql("select id from harness_thread where id in (:ids) order by id for update")
            .param("ids", threadIds)
            .query(UUID.class)
            .list();
    locked.forEach(guard::requireFree);
  }

  /**
   * Takes the exact transaction advisory key used by Harness ThreadStore.lockTree before row locks.
   */
  private void lockTreeAdvisory(UUID rootThreadId) {
    jdbc.sql(
            "select true from pg_advisory_xact_lock(hashtextextended('harness-tree:' || cast(:root as text), 0))")
        .param("root", rootThreadId)
        .query(Boolean.class)
        .single();
  }

  private ThreadOperationGuard guard() {
    ThreadOperationGuard guard = guards.getIfAvailable();
    if (guard == null) {
      throw new IllegalStateException("ThreadOperationGuard bean is required for Thread writes");
    }
    return guard;
  }
}
