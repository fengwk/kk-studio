package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.UUID;

/**
 * After authorization, serialize admission with operation applicants in the same transaction. Keep
 * the kernel's tree → session → thread order. Never hold these locks across host I/O.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
public class ThreadOperationAdmission {
  private final JdbcClient jdbc;
  private final ThreadOperationGuard guard;

  public ThreadOperationAdmission(JdbcClient jdbc, ThreadOperationGuard guard) {
    this.jdbc = jdbc;
    this.guard = guard;
  }

  public void requireFree(UUID threadId) {
    lockAndCheckSource(threadId, "for key share of s");
  }

  /** Branch and fork creation need the session update lock; taking key share first can deadlock. */
  public void requireFreeForBranch(UUID threadId) {
    lockAndCheckSource(threadId, "for update of s");
  }

  private void lockAndCheckSource(UUID threadId, String sessionLock) {
    lockTree(threadId);
    jdbc.sql(
            """
        select s.id from harness_session s join harness_thread t on t.session_id = s.id
        where t.id = :thread and t.kind = 'USER' and t.root_thread_id = t.id
        """
                + sessionLock)
        .param("thread", threadId)
        .query(UUID.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("thread"));
    lockAndCheck(threadId);
  }

  /**
   * The caller holds the product session placement lock, excluding new public roots. Returns locked
   * roots.
   */
  public List<UUID> requireFreeSession(UUID sessionId) {
    List<UUID> roots =
        jdbc.sql(
                """
        select id from harness_thread where session_id = :session and kind = 'USER'
          and root_thread_id = id order by id
        """)
            .param("session", sessionId)
            .query(UUID.class)
            .list();
    roots.forEach(this::lockTree);
    jdbc.sql("select id from harness_session where id = :session for update")
        .param("session", sessionId)
        .query(UUID.class)
        .single();
    roots.forEach(this::lockAndCheck);
    return List.copyOf(roots);
  }

  private void lockAndCheck(UUID threadId) {
    jdbc.sql("select id from harness_thread where id = :thread for update")
        .param("thread", threadId)
        .query(UUID.class)
        .single();
    guard.requireFree(threadId);
  }

  /** Same transaction advisory key as PostgresqlHarnessLocks.lockTree. */
  private void lockTree(UUID rootThreadId) {
    jdbc.sql(
            "select true from pg_advisory_xact_lock(hashtextextended('harness-tree:' || cast(:root as text), 0))")
        .param("root", rootThreadId)
        .query(Boolean.class)
        .single();
  }
}
