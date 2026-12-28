package fun.fengwk.kkstudio.chatspace;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationGuard;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Persistent per-Thread operation occupancy. Rows commit before host I/O and are released later;
 * thread_id primary key excludes concurrent writers without holding database row locks during I/O.
 */
@Component
public class ChatSpaceThreadOperations implements ThreadOperationGuard {
  public static final String KIND_WORKSPACE_REBUILD = "WORKSPACE_REBUILD";
  public static final String KIND_WORKSPACE_MERGE = "WORKSPACE_MERGE";
  public static final String CONFLICT_REASON = "THREAD_OPERATION_CONFLICT";
  private static final Set<String> ALLOWED_KINDS =
      Set.of(KIND_WORKSPACE_REBUILD, KIND_WORKSPACE_MERGE);

  private final JdbcClient jdbc;

  public ChatSpaceThreadOperations(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Fails with 409 if any operation currently occupies this Thread. */
  @Override
  @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
  public void requireFree(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    boolean occupied =
        jdbc.sql("select 1 from chat_space_thread_operation where thread_id = :thread")
            .param("thread", threadId)
            .query(Integer.class)
            .optional()
            .isPresent();
    if (occupied) {
      throw conflict();
    }
  }

  /**
   * Atomically occupies all given Threads for one operation inside the current transaction. Rows
   * are inserted in ascending database UUID order; any conflict rolls back the whole set.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void acquire(UUID actor, UUID spaceId, UUID operationId, String kind, List<UUID> threads) {
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(spaceId, "spaceId");
    Objects.requireNonNull(operationId, "operationId");
    if (kind == null || !ALLOWED_KINDS.contains(kind) || threads == null || threads.isEmpty()) {
      throw new IllegalArgumentException("Invalid thread operation occupancy request");
    }
    var ordered = new TreeSet<>(UuidOrder.COMPARATOR);
    ordered.addAll(threads);
    try {
      for (UUID threadId : ordered) {
        jdbc.sql(
                """
                insert into chat_space_thread_operation
                  (thread_id, operation_id, space_id, kind, actor_user_id)
                values (:thread, :operation, :space, :kind, :actor)
                """)
            .param("thread", threadId)
            .param("operation", operationId)
            .param("space", spaceId)
            .param("kind", kind)
            .param("actor", actor)
            .update();
      }
    } catch (DuplicateKeyException occupied) {
      throw conflict();
    }
  }

  /** Releases only the rows owned by this operation instance; returns released row count. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public int release(UUID operationId) {
    Objects.requireNonNull(operationId, "operationId");
    return jdbc.sql("delete from chat_space_thread_operation where operation_id = :operation")
        .param("operation", operationId)
        .update();
  }

  @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
  public long countOwned(UUID operationId) {
    Objects.requireNonNull(operationId, "operationId");
    return jdbc.sql(
            "select count(*) from chat_space_thread_operation where operation_id = :operation")
        .param("operation", operationId)
        .query(Long.class)
        .single();
  }

  @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
  public List<UUID> threadIdsOf(UUID operationId) {
    Objects.requireNonNull(operationId, "operationId");
    return jdbc.sql(
            "select thread_id from chat_space_thread_operation where operation_id = :operation")
        .param("operation", operationId)
        .query(UUID.class)
        .list();
  }

  @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
  public UUID rebuildOperationAt(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return jdbc.sql(
            "select operation_id from chat_space_thread_operation where thread_id = :thread and kind = 'WORKSPACE_REBUILD'")
        .param("thread", threadId)
        .query(UUID.class)
        .optional()
        .orElse(null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public int reassign(UUID fromOperationId, UUID toOperationId) {
    Objects.requireNonNull(fromOperationId, "fromOperationId");
    Objects.requireNonNull(toOperationId, "toOperationId");
    return jdbc.sql(
            "update chat_space_thread_operation set operation_id = :to where operation_id = :from")
        .param("to", toOperationId)
        .param("from", fromOperationId)
        .update();
  }

  private static DomainException conflict() {
    return DomainException.conflict(CONFLICT_REASON, "Thread is occupied by another operation");
  }
}
