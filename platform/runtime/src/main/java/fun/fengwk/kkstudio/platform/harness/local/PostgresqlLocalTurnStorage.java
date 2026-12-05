package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.jdbc.core.RowMapper;

import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlDriverStorageFactory;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlDriverWorkStorage;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Local turn private rows, using the current Harness transaction and its Driver lock rank. */
public final class PostgresqlLocalTurnStorage
    implements LocalTurnStore, PostgresqlDriverWorkStorage {

  private static final RowMapper<Turn> TURN = PostgresqlLocalTurnStorage::mapTurn;

  private final PostgresqlHarnessTransaction tx;

  PostgresqlLocalTurnStorage(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  public static PostgresqlDriverStorageFactory factory() {
    return new PostgresqlDriverStorageFactory(
        LocalAgentDriver.ID, Set.of(LocalTurnWorker.TYPE), PostgresqlLocalTurnStorage::new);
  }

  @Override
  public Optional<Turn> find(UUID id) {
    tx.checkOpen();
    Objects.requireNonNull(id, "id");
    return tx.queryOne("select * from local_turn_execution where id = ?", TURN, id);
  }

  @Override
  public Optional<Turn> lock(UUID id) {
    tx.checkOpen();
    Objects.requireNonNull(id, "id");
    LockKey key = LockKey.driver(id);
    tx.requireCanLock(key);
    Optional<Turn> turn =
        tx.queryOne("select * from local_turn_execution where id = ? for update", TURN, id);
    turn.ifPresent(ignored -> tx.lockResource(key));
    return turn;
  }

  @Override
  public List<Turn> forThread(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        "select * from local_turn_execution where thread_id = ? order by id", TURN, threadId);
  }

  @Override
  public void insert(Turn turn) {
    tx.checkOpen();
    Objects.requireNonNull(turn, "turn");
    Objects.requireNonNull(turn.id(), "turn.id");
    Objects.requireNonNull(turn.sessionId(), "turn.sessionId");
    Objects.requireNonNull(turn.threadId(), "turn.threadId");
    Objects.requireNonNull(turn.startEntryId(), "turn.startEntryId");
    Objects.requireNonNull(turn.environmentId(), "turn.environmentId");
    Objects.requireNonNull(turn.frozenPlan(), "turn.frozenPlan");
    tx.requireLocked(LockKey.thread(turn.threadId()));
    LockKey key = LockKey.driver(turn.id());
    tx.requireCanLock(key);
    tx.updateJdbc(
        """
        insert into local_turn_execution (
            id, session_id, thread_id, turn_start_entry_id, environment_id, frozen_plan
        ) values (?, ?, ?, ?, ?, cast(? as jsonb))
        """,
        turn.id(),
        turn.sessionId(),
        turn.threadId(),
        turn.startEntryId(),
        turn.environmentId(),
        turn.frozenPlan());
    tx.lockResource(key);
  }

  @Override
  public void authorize(UUID id, UUID daemonInstanceId, UUID routeGeneration) {
    tx.checkOpen();
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(routeGeneration, "routeGeneration");
    Turn turn = requireLockedTurn(id);
    if (turn.daemonInstanceId() != null || turn.routeGeneration() != null) {
      if (daemonInstanceId.equals(turn.daemonInstanceId())
          && routeGeneration.equals(turn.routeGeneration())) {
        return;
      }
      throw new IllegalStateException("local turn route authorization is immutable");
    }
    int updated =
        tx.updateJdbc(
            """
            update local_turn_execution
            set start_state = 'STARTING', daemon_instance_id = ?, route_generation = ?,
                updated_at = current_timestamp
            where id = ? and start_state = 'READY'
            """,
            daemonInstanceId,
            routeGeneration,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void accept(UUID id) {
    tx.checkOpen();
    Turn turn = requireLockedTurn(id);
    if (turn.accepted()) {
      return;
    }
    if (turn.daemonInstanceId() == null || turn.routeGeneration() == null) {
      throw new IllegalStateException("local turn cannot be accepted before route authorization");
    }
    int updated =
        tx.updateJdbc(
            """
            update local_turn_execution
            set start_state = 'ACCEPTED', updated_at = current_timestamp
            where id = ? and start_state = 'STARTING'
            """,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void advance(UUID id, UUID epoch, long cursor, String nativeSessionId) {
    tx.checkOpen();
    Objects.requireNonNull(epoch, "epoch");
    Turn turn = requireLockedTurn(id);
    if (turn.epoch() != null && !turn.epoch().equals(epoch)) {
      throw new IllegalStateException("local turn stream epoch is immutable");
    }
    if (cursor <= 0 || cursor - 1 != turn.cursor()) {
      throw new IllegalArgumentException("local turn cursor must advance by exactly one");
    }
    int updated =
        tx.updateJdbc(
            """
            update local_turn_execution
            set stream_epoch = ?, event_cursor = ?, native_session_id = coalesce(?, native_session_id),
                updated_at = current_timestamp
            where id = ?
            """,
            epoch,
            cursor,
            nativeSessionId,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void end(UUID id, UUID endEntryId, String terminalStatus) {
    tx.checkOpen();
    Objects.requireNonNull(endEntryId, "endEntryId");
    Objects.requireNonNull(terminalStatus, "terminalStatus");
    Turn turn = requireLockedTurn(id);
    if (turn.terminalStatus() != null) {
      if (endEntryId.equals(turn.endEntryId()) && terminalStatus.equals(turn.terminalStatus())) {
        return;
      }
      throw new IllegalStateException("local turn terminal state is immutable");
    }
    int updated =
        tx.updateJdbc(
            """
            update local_turn_execution
            set turn_end_entry_id = ?, terminal_status = ?, updated_at = current_timestamp
            where id = ? and terminal_status is null
            """,
            endEntryId,
            terminalStatus,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void deleteThread(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    tx.requireLocked(LockKey.thread(threadId));
    for (Turn turn : forThread(threadId)) {
      tx.requireLocked(LockKey.driver(turn.id()));
    }
    tx.updateJdbc("delete from local_turn_execution where thread_id = ?", threadId);
  }

  @Override
  public Optional<UUID> workOwner(UUID targetId) {
    tx.checkOpen();
    Objects.requireNonNull(targetId, "targetId");
    return tx.queryOne(
        "select thread_id from local_turn_execution where id = ?",
        (resultSet, rowNumber) -> resultSet.getObject("thread_id", UUID.class),
        targetId);
  }

  @Override
  public boolean workTargetExists(UUID targetId) {
    tx.checkOpen();
    Objects.requireNonNull(targetId, "targetId");
    return Boolean.TRUE.equals(
        tx.queryForObject(
            "select exists (select 1 from local_turn_execution where id = ?)",
            Boolean.class,
            targetId));
  }

  private Turn requireLockedTurn(UUID id) {
    Objects.requireNonNull(id, "id");
    tx.requireLocked(LockKey.driver(id));
    return find(id)
        .orElseThrow(() -> new IllegalArgumentException("local turn " + id + " does not exist"));
  }

  private static Turn mapTurn(ResultSet resultSet, int rowNumber) throws SQLException {
    Long cursor = resultSet.getObject("event_cursor", Long.class);
    return new Turn(
        resultSet.getObject("id", UUID.class),
        resultSet.getObject("session_id", UUID.class),
        resultSet.getObject("thread_id", UUID.class),
        resultSet.getObject("turn_start_entry_id", UUID.class),
        resultSet.getObject("environment_id", UUID.class),
        resultSet.getString("frozen_plan"),
        resultSet.getObject("daemon_instance_id", UUID.class),
        resultSet.getObject("route_generation", UUID.class),
        "ACCEPTED".equals(resultSet.getString("start_state")),
        resultSet.getObject("stream_epoch", UUID.class),
        cursor == null ? 0 : cursor,
        resultSet.getString("native_session_id"),
        resultSet.getObject("turn_end_entry_id", UUID.class),
        resultSet.getString("terminal_status"));
  }
}
