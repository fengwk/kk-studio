package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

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

  public void requireFree(Long threadId) {
    lockAndCheckSource(threadId, "for key share of s");
  }

  /** Branch and fork creation need the session update lock; taking key share first can deadlock. */
  public void requireFreeForBranch(Long threadId) {
    lockAndCheckSource(threadId, "for update of s");
  }

  private void lockAndCheckSource(Long threadId, String sessionLock) {
    lockTree(threadId);
    jdbc.sql(
            """
        select s.id from harness_session s join harness_thread t on t.session_id = s.id
        where t.id = :thread and t.kind = 'USER' and t.root_thread_id = t.id
        """
                + sessionLock)
        .param("thread", threadId)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("thread"));
    lockAndCheck(threadId);
  }

  /**
   * The caller holds the product session placement lock, excluding new public roots. Returns locked
   * roots.
   */
  public List<Long> requireFreeSession(Long sessionId) {
    List<Long> roots =
        jdbc.sql(
                """
        select id from harness_thread where session_id = :session and kind = 'USER'
          and root_thread_id = id order by id
        """)
            .param("session", sessionId)
            .query(Long.class)
            .list();
    roots.forEach(this::lockTree);
    jdbc.sql("select id from harness_session where id = :session for update")
        .param("session", sessionId)
        .query(Long.class)
        .single();
    roots.forEach(this::lockAndCheck);
    return List.copyOf(roots);
  }

  /** After product locks, orders both public trees before entering a kernel control operation. */
  void lockExecutionTrees(Long sourceRoot, Long targetRoot) {
    Stream.of(sourceRoot, targetRoot).distinct().sorted().forEach(this::lockTree);
  }

  /**
   * Locks the given Thread roots in canonical tree → session → thread order without consulting the
   * occupancy guard. Used by the operation that already owns its occupancy (or is about to acquire
   * it before commit); advisory tree keys are locked in ascending numeric ID order before session
   * and thread row locks, and callers acquire any Work row lock only afterwards.
   */
  public void lockOwnedThreads(Collection<Long> threadIds) {
    if (threadIds == null || threadIds.isEmpty()) {
      throw new IllegalArgumentException("Owned threads must be non-empty");
    }
    var ordered = new TreeSet<Long>();
    ordered.addAll(threadIds);
    ordered.forEach(this::lockTree);
    var sessions = new TreeSet<Long>();
    sessions.addAll(
        jdbc.sql("select distinct session_id from harness_thread where id in (:threads)")
            .param("threads", ordered)
            .query(Long.class)
            .list());
    for (Long session : sessions) {
      jdbc.sql("select id from harness_session where id = :session for key share")
          .param("session", session)
          .query(Long.class)
          .optional()
          .orElseThrow(() -> DomainException.notFound("session"));
    }
    for (Long thread : ordered) {
      jdbc.sql("select id from harness_thread where id = :thread for update")
          .param("thread", thread)
          .query(Long.class)
          .optional()
          .orElseThrow(() -> DomainException.notFound("thread"));
    }
  }

  private void lockAndCheck(Long threadId) {
    jdbc.sql("select id from harness_thread where id = :thread for update")
        .param("thread", threadId)
        .query(Long.class)
        .single();
    guard.requireFree(threadId);
  }

  /** Same transaction advisory key as PostgresqlHarnessLocks.lockTree. */
  private void lockTree(Long rootThreadId) {
    jdbc.sql(
            "select true from pg_advisory_xact_lock(hashtextextended('harness-tree:' || cast(:root as text), 0))")
        .param("root", rootThreadId)
        .query(Boolean.class)
        .single();
  }
}
