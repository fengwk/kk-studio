package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRouteOwnerSql;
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

  /** Serializes a Local write with route replacement using the transaction's current connection. */
  public boolean requireCurrentRoute(
      UUID environmentId, UUID nodeId, UUID instance, UUID generation) {
    tx.checkOpen();
    return tx.queryOne(
            """
        select 1 from environment_connection where environment_id = ? and cluster_node_id = ?
          and daemon_instance_id = ? and route_generation = ? and status = 'READY'
          and lease_until > statement_timestamp() and %s
        for share
        """
                .formatted(EnvironmentRouteOwnerSql.eligible("environment_connection")),
            (rs, row) -> rs.getInt(1),
            environmentId,
            nodeId,
            instance,
            generation)
        .isPresent();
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
  public Optional<Turn> find(UUID threadId, UUID turnStartEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    return tx.queryOne(
        "select * from local_turn_execution where thread_id = ? and turn_start_entry_id = ?",
        TURN,
        threadId,
        turnStartEntryId);
  }

  @Override
  public Optional<Turn> lock(UUID threadId, UUID turnStartEntryId) {
    return find(threadId, turnStartEntryId).flatMap(turn -> lock(turn.id()));
  }

  @Override
  public List<Turn> forThread(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        "select * from local_turn_execution where thread_id = ? order by id", TURN, threadId);
  }

  @Override
  public boolean hasOpenTurn(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Boolean found =
        tx.queryForObject(
            "select exists(select 1 from local_turn_execution where thread_id = ? and terminal_status is null)",
            Boolean.class,
            threadId);
    return Boolean.TRUE.equals(found);
  }

  @Override
  public List<Turn> openTurns(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        "select * from local_turn_execution where thread_id = ? and terminal_status is null order by id",
        TURN,
        threadId);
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
    Objects.requireNonNull(turn.plan(), "turn.plan");
    Objects.requireNonNull(turn.journal(), "turn.journal");
    tx.requireLocked(LockKey.thread(turn.threadId()));
    LockKey key = LockKey.driver(turn.id());
    tx.requireCanLock(key);
    tx.updateJdbc(
        """
        insert into local_turn_execution (
            id, session_id, thread_id, turn_start_entry_id, environment_id, plan, journal
        ) values (?, ?, ?, ?, ?, cast(? as jsonb), cast(? as jsonb))
        """,
        turn.id(),
        turn.sessionId(),
        turn.threadId(),
        turn.startEntryId(),
        turn.environmentId(),
        turn.plan(),
        turn.journal());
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
            set start_status = 'STARTING', daemon_instance_id = ?, route_generation = ?,
                updated_at = current_timestamp
            where id = ? and start_status = 'READY'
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
            set start_status = 'ACCEPTED', updated_at = current_timestamp
            where id = ? and start_status = 'STARTING'
            """,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void advance(UUID id, String epoch, long cursor, String nativeSessionId) {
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
  public void advanceBatch(
      UUID id, String epoch, long previousCursor, long cursor, String nativeSessionId) {
    tx.checkOpen();
    var turn = requireLockedTurn(id);
    if (turn.cursor() != previousCursor
        || cursor <= previousCursor
        || turn.epoch() != null && !turn.epoch().equals(epoch)) {
      throw new IllegalArgumentException("Invalid local batch cursor");
    }
    int updated =
        tx.updateJdbc(
            "update local_turn_execution set stream_epoch = ?, event_cursor = ?, native_session_id = coalesce(?, native_session_id), updated_at = current_timestamp where id = ?",
            epoch,
            cursor,
            nativeSessionId,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void closeStep(UUID id, UUID endEntryId) {
    tx.checkOpen();
    requireLockedTurn(id);
    Objects.requireNonNull(endEntryId, "endEntryId");
    int updated =
        tx.updateJdbc(
            "update local_turn_execution set last_step_entry_id = ?, updated_at = current_timestamp where id = ?",
            endEntryId,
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
    if (questionProjection(journalOf(turn)) != null) {
      notifyQuestion(turn.threadId());
    }
  }

  @Override
  public void journal(UUID id, String json) {
    Turn turn = requireLockedTurn(id);
    var before = journalOf(turn);
    var after = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(json);
    if (!after.has("question") && after.has("answerRequestId")) {
      new LocalAnswerJournal(after).closeQuestion();
    }
    PostgresqlHarnessTransaction.requireSingleUpdate(
        tx.updateJdbc(
            """
        update local_turn_execution set journal = cast(? as jsonb),
            updated_at = current_timestamp where id = ?
        """,
            after.toString(),
            id),
        "local turn",
        id);
    if (turn.terminalStatus() == null
        && !Objects.equals(questionProjection(before), questionProjection(after))) {
      notifyQuestion(turn.threadId());
    }
  }

  private static JsonNode journalOf(Turn turn) {
    return HarnessJson.STRICT_DECIMAL.readTree(turn.journal());
  }

  private record QuestionProjection(String id, String attemptId, @Nullable String status) {}

  private static QuestionProjection questionProjection(JsonNode journal) {
    var frame = journal.path("question");
    if (!frame.path("question").path("questions").isArray()
        || frame.path("requestId").asString().isEmpty()) {
      return null;
    }
    String attemptId = journal.path("answerRequestId").asString();
    String status = journal.path("answerAttempts").path(attemptId).path("status").asString(null);
    return "ACCEPTED".equals(status)
        ? null
        : new QuestionProjection(
            journal.required("questionInteractionId").asString(), attemptId, status);
  }

  private void notifyQuestion(UUID threadId) {
    tx.notifyToolInteraction(tx.threads().find(threadId).orElseThrow().rootThreadId());
  }

  @Override
  public Optional<Binding> binding(UUID threadId) {
    tx.checkOpen();
    return tx.queryOne(
        "select * from local_thread_binding where thread_id = ?",
        (rs, row) ->
            new Binding(
                rs.getObject("thread_id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getObject("actor_user_id", UUID.class),
                rs.getObject("agent_id", UUID.class),
                rs.getObject("environment_id", UUID.class),
                rs.getString("cwd"),
                rs.getString("runtime"),
                rs.getString("config_hash"),
                rs.getObject("last_head_entry_id", UUID.class),
                rs.getString("native_session_id"),
                rs.getString("last_context_hash")),
        threadId);
  }

  @Override
  public void bind(Binding b) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(b.threadId()));
    tx.updateJdbc(
        """
        insert into local_thread_binding (thread_id, session_id, actor_user_id, agent_id,
            environment_id, cwd, runtime, config_hash, last_head_entry_id,
            native_session_id, last_context_hash) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        on conflict (thread_id) do update set actor_user_id = excluded.actor_user_id,
            agent_id = excluded.agent_id, environment_id = excluded.environment_id, cwd = excluded.cwd,
            runtime = excluded.runtime, config_hash = excluded.config_hash,
            last_head_entry_id = excluded.last_head_entry_id, native_session_id = excluded.native_session_id,
            last_context_hash = excluded.last_context_hash, updated_at = current_timestamp
        """,
        b.threadId(),
        b.sessionId(),
        b.actorId(),
        b.agentId(),
        b.environmentId(),
        b.cwd(),
        b.runtime(),
        b.fingerprint(),
        b.head(),
        b.nativeSessionId(),
        b.contextHash());
  }

  @Override
  public void unbind(UUID threadId) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(threadId));
    tx.updateJdbc("delete from local_thread_binding where thread_id = ?", threadId);
  }

  @Override
  public void deleteThread(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    tx.requireLocked(LockKey.thread(threadId));
    boolean hasQuestion = false;
    for (Turn turn : forThread(threadId)) {
      tx.requireLocked(LockKey.driver(turn.id()));
      hasQuestion |= turn.terminalStatus() == null && questionProjection(journalOf(turn)) != null;
    }
    if (hasQuestion) {
      notifyQuestion(threadId);
    }
    unbind(threadId);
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
        resultSet.getString("plan"),
        resultSet.getString("journal"),
        resultSet.getObject("daemon_instance_id", UUID.class),
        resultSet.getObject("route_generation", UUID.class),
        "ACCEPTED".equals(resultSet.getString("start_status")),
        resultSet.getString("stream_epoch"),
        cursor == null ? 0 : cursor,
        resultSet.getString("native_session_id"),
        resultSet.getObject("turn_end_entry_id", UUID.class),
        resultSet.getObject("last_step_entry_id", UUID.class),
        resultSet.getString("terminal_status"));
  }
}
