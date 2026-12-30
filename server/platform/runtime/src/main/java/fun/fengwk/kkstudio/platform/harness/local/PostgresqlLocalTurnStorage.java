package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRouteOwnerSql;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlDriverStorageFactory;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlDriverWorkStorage;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Local turn private rows, using the current Harness transaction and its Driver lock rank. */
public final class PostgresqlLocalTurnStorage
    implements LocalExecutionStore, PostgresqlDriverWorkStorage {

  private static final RowMapper<Execution> TURN = PostgresqlLocalTurnStorage::mapTurn;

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
      Long environmentId, UUID nodeId, UUID instance, UUID generation) {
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
  public Optional<Execution> find(Long id) {
    tx.checkOpen();
    Objects.requireNonNull(id, "id");
    return tx.queryOne("select * from local_execution where id = ?", TURN, id);
  }

  @Override
  public Optional<Execution> lock(Long id) {
    tx.checkOpen();
    Objects.requireNonNull(id, "id");
    LockKey key = LockKey.driver(id);
    tx.requireCanLock(key);
    Optional<Execution> turn =
        tx.queryOne("select * from local_execution where id = ? for update", TURN, id);
    turn.ifPresent(ignored -> tx.lockResource(key));
    return turn;
  }

  @Override
  public List<Execution> forThread(Long threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        "select * from local_execution where thread_id = ? order by id", TURN, threadId);
  }

  @Override
  public List<Execution> openExecutionsBatch(Collection<Long> threadIds) {
    tx.checkOpen();
    List<Long> ids = threadIds.stream().distinct().toList();
    if (ids.isEmpty()) {
      return List.of();
    }
    return tx.queryList(
        "select * from local_execution where thread_id in ("
            + PostgresqlHarnessTransaction.placeholders(ids.size())
            + ") and terminal_status is null order by thread_id, id",
        TURN,
        ids.toArray());
  }

  @Override
  public List<Execution> openExecutions(Long threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        "select * from local_execution where thread_id = ? and terminal_status is null order by id",
        TURN,
        threadId);
  }

  @Override
  public Optional<Long> activeStepRunId(Long threadId) {
    tx.checkOpen();
    return tx.queryOne(
        """
        select id from local_execution
        where thread_id = ? and terminal_status is null
          and journal ->> 'stop' is distinct from 'true'
          and jsonb_typeof(journal #> '{checkpoint,openStep}') = 'object'
        order by id limit 1
        """,
        (rs, row) -> rs.getObject("id", Long.class),
        threadId);
  }

  @Override
  public void insert(Execution turn) {
    tx.checkOpen();
    Objects.requireNonNull(turn, "turn");
    Objects.requireNonNull(turn.id(), "turn.id");
    Objects.requireNonNull(turn.sessionId(), "turn.sessionId");
    Objects.requireNonNull(turn.threadId(), "turn.threadId");
    Objects.requireNonNull(turn.launchEntryId(), "turn.launchEntryId");
    Objects.requireNonNull(turn.environmentId(), "turn.environmentId");
    Objects.requireNonNull(turn.plan(), "turn.plan");
    Objects.requireNonNull(turn.journal(), "turn.journal");
    tx.requireLocked(LockKey.thread(turn.threadId()));
    LockKey key = LockKey.driver(turn.id());
    tx.requireCanLock(key);
    tx.updateJdbc(
        """
        insert into local_execution (
            id, session_id, thread_id, launch_entry_id, environment_id, plan, journal
        ) values (?, ?, ?, ?, ?, cast(? as jsonb), cast(? as jsonb))
        """,
        turn.id(),
        turn.sessionId(),
        turn.threadId(),
        turn.launchEntryId(),
        turn.environmentId(),
        turn.plan(),
        turn.journal());
    tx.lockResource(key);
  }

  @Override
  public void authorize(Long id, UUID daemonInstanceId, UUID routeGeneration) {
    tx.checkOpen();
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(routeGeneration, "routeGeneration");
    Execution turn = requireLockedTurn(id);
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
            update local_execution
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
  public void accept(Long id) {
    tx.checkOpen();
    Execution turn = requireLockedTurn(id);
    if (turn.accepted()) {
      return;
    }
    if (turn.daemonInstanceId() == null || turn.routeGeneration() == null) {
      throw new IllegalStateException("local turn cannot be accepted before route authorization");
    }
    int updated =
        tx.updateJdbc(
            """
            update local_execution
            set start_status = 'ACCEPTED', updated_at = current_timestamp
            where id = ? and start_status = 'STARTING'
            """,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void advanceBatch(
      Long id, String epoch, long previousCursor, long cursor, String nativeSessionId) {
    tx.checkOpen();
    var turn = requireLockedTurn(id);
    if (turn.cursor() != previousCursor
        || cursor <= previousCursor
        || turn.epoch() != null && !turn.epoch().equals(epoch)) {
      throw new IllegalArgumentException("Invalid local batch cursor");
    }
    int updated =
        tx.updateJdbc(
            "update local_execution set stream_epoch = ?, event_cursor = ?, native_session_id = coalesce(?, native_session_id), updated_at = current_timestamp where id = ?",
            epoch,
            cursor,
            nativeSessionId,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void closeStep(Long id, Long lastTurnEndEntryId) {
    tx.checkOpen();
    requireLockedTurn(id);
    Objects.requireNonNull(lastTurnEndEntryId, "lastTurnEndEntryId");
    int updated =
        tx.updateJdbc(
            "update local_execution set last_turn_end_entry_id = ?, updated_at = current_timestamp where id = ?",
            lastTurnEndEntryId,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
  }

  @Override
  public void end(Long id, Long terminalEntryId, String terminalStatus) {
    tx.checkOpen();
    Objects.requireNonNull(terminalEntryId, "terminalEntryId");
    Objects.requireNonNull(terminalStatus, "terminalStatus");
    Execution turn = requireLockedTurn(id);
    if (turn.terminalStatus() != null) {
      if (terminalEntryId.equals(turn.terminalEntryId())
          && terminalStatus.equals(turn.terminalStatus())) {
        return;
      }
      throw new IllegalStateException("local turn terminal state is immutable");
    }
    int updated =
        tx.updateJdbc(
            """
            update local_execution
            set terminal_entry_id = ?, terminal_status = ?, updated_at = current_timestamp
            where id = ? and terminal_status is null
            """,
            terminalEntryId,
            terminalStatus,
            id);
    PostgresqlHarnessTransaction.requireSingleUpdate(updated, "local turn", id);
    // A process that disappeared could not report how its subagents ended.
    tx.updateJdbc(
        """
        update local_subagent set status = 'UNKNOWN', ended_at = current_timestamp,
            updated_at = current_timestamp
        where run_id = ? and status = 'RUNNING'
        """,
        id);
    if (hasInteraction(turn)) {
      notifyInteraction(turn.threadId());
    }
  }

  @Override
  public void journal(Long id, String json) {
    Execution turn = requireLockedTurn(id);
    var before = journalOf(turn);
    var after = (ObjectNode) JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, json);
    if (!after.has("question") && after.has("answerRequestId")) {
      new LocalAnswerJournal(after).closeQuestion();
    }
    PostgresqlHarnessTransaction.requireSingleUpdate(
        tx.updateJdbc(
            """
        update local_execution set journal = cast(? as jsonb),
            updated_at = current_timestamp where id = ?
        """,
            after.toString(),
            id),
        "local turn",
        id);
    if (turn.terminalStatus() == null
        && !(Objects.equals(questionProjection(before), questionProjection(after))
            && LocalApprovalJournal.projection(before)
                .equals(LocalApprovalJournal.projection(after)))) {
      notifyInteraction(turn.threadId());
    }
  }

  @Override
  public void delete(Long id) {
    tx.checkOpen();
    Objects.requireNonNull(id, "id");
    tx.requireLocked(LockKey.driver(id));
    tx.updateJdbc("delete from local_execution where id = ?", id);
  }

  @Override
  public void saveSubagent(Execution execution, LocalStepFrame.Subagent subagent) {
    tx.checkOpen();
    tx.requireLocked(LockKey.driver(execution.id()));
    tx.updateJdbc(
        """
        insert into local_subagent (run_id, subagent_id, session_id, thread_id, parent_id,
            tool_call_id, title, status, incomplete, ended_at)
        values (?, ?, ?, ?, ?, ?, ?, ?, ?, case when ? = 'RUNNING' then null else current_timestamp end)
        on conflict (run_id, subagent_id) do update set parent_id = excluded.parent_id,
            tool_call_id = excluded.tool_call_id, title = excluded.title, status = excluded.status,
            incomplete = local_subagent.incomplete or excluded.incomplete,
            ended_at = excluded.ended_at, updated_at = current_timestamp
        """,
        execution.id(),
        subagent.subagentId(),
        execution.sessionId(),
        execution.threadId(),
        subagent.parentId(),
        subagent.callId(),
        subagent.title(),
        subagent.status(),
        Boolean.TRUE.equals(subagent.truncated()),
        subagent.status());
  }

  @Override
  public void saveSubagentItem(Long runId, LocalStepFrame.SubagentItem item) {
    tx.checkOpen();
    tx.requireLocked(LockKey.driver(runId));
    tx.updateJdbc(
        """
        insert into local_subagent_item (run_id, subagent_id, item_index, revision, kind, content)
        select run_id, subagent_id, ?, ?, ?, cast(? as jsonb) from local_subagent
        where run_id = ? and subagent_id = ?
        on conflict (run_id, subagent_id, item_index) do update set revision = excluded.revision,
            kind = excluded.kind, content = excluded.content, updated_at = current_timestamp
        """,
        item.index(),
        item.seq(),
        item.kind().toUpperCase(Locale.ROOT),
        HarnessJson.STRICT_DECIMAL
            .valueToTree(item.tool() == null ? Map.of("text", item.text()) : item.tool())
            .toString(),
        runId,
        item.subagentId());
  }

  @Override
  public void markSubagentIncomplete(Long runId, String subagentId) {
    tx.checkOpen();
    tx.requireLocked(LockKey.driver(runId));
    tx.updateJdbc(
        """
        update local_subagent set incomplete = true, updated_at = current_timestamp
        where run_id = ? and subagent_id = ?
        """,
        runId,
        subagentId);
  }

  private static JsonNode journalOf(Execution turn) {
    return JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, turn.journal());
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

  private static boolean hasInteraction(Execution turn) {
    var journal = journalOf(turn);
    return questionProjection(journal) != null
        || !LocalApprovalJournal.projection(journal).isEmpty();
  }

  private void notifyInteraction(Long threadId) {
    tx.notifyToolInteraction(tx.threads().find(threadId).orElseThrow().rootThreadId());
  }

  @Override
  public Optional<Binding> binding(Long threadId) {
    tx.checkOpen();
    return tx.queryOne(
        "select * from local_thread_binding where thread_id = ?",
        (rs, row) ->
            new Binding(
                rs.getObject("thread_id", Long.class),
                rs.getObject("session_id", Long.class),
                rs.getObject("actor_user_id", Long.class),
                rs.getObject("agent_id", Long.class),
                rs.getObject("environment_id", Long.class),
                rs.getString("cwd"),
                rs.getString("preparation"),
                rs.getString("config_hash"),
                rs.getObject("last_head_entry_id", Long.class),
                rs.getString("native_session_id")),
        threadId);
  }

  @Override
  public void bind(Binding b) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(b.threadId()));
    tx.updateJdbc(
        """
        insert into local_thread_binding (thread_id, session_id, actor_user_id, agent_id,
            environment_id, cwd, preparation, config_hash,
            last_head_entry_id, native_session_id) values (?, ?, ?, ?, ?, ?, cast(? as jsonb), ?, ?, ?)
        on conflict (thread_id) do update set session_id = excluded.session_id,
            actor_user_id = excluded.actor_user_id,
            agent_id = excluded.agent_id, environment_id = excluded.environment_id, cwd = excluded.cwd,
            preparation = excluded.preparation, config_hash = excluded.config_hash,
            last_head_entry_id = excluded.last_head_entry_id, native_session_id = excluded.native_session_id,
            updated_at = current_timestamp
        """,
        b.threadId(),
        b.sessionId(),
        b.actorId(),
        b.agentId(),
        b.environmentId(),
        b.cwd(),
        b.preparation(),
        b.configHash(),
        b.head(),
        b.nativeSessionId());
  }

  @Override
  public void unbind(Long threadId) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(threadId));
    tx.updateJdbc("delete from local_thread_binding where thread_id = ?", threadId);
  }

  @Override
  public void deleteThread(Long threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    tx.requireLocked(LockKey.thread(threadId));
    boolean hasInteraction = false;
    for (Execution turn : forThread(threadId)) {
      tx.requireLocked(LockKey.driver(turn.id()));
      hasInteraction |= turn.terminalStatus() == null && hasInteraction(turn);
    }
    if (hasInteraction) {
      notifyInteraction(threadId);
    }
    unbind(threadId);
    tx.updateJdbc(
        """
        delete from local_subagent_item i using local_subagent s
        where s.run_id = i.run_id and s.subagent_id = i.subagent_id and s.thread_id = ?
        """,
        threadId);
    tx.updateJdbc("delete from local_subagent where thread_id = ?", threadId);
    tx.updateJdbc("delete from local_execution where thread_id = ?", threadId);
  }

  @Override
  public Optional<Long> workOwner(Long targetId) {
    tx.checkOpen();
    Objects.requireNonNull(targetId, "targetId");
    return tx.queryOne(
        "select thread_id from local_execution where id = ?",
        (resultSet, rowNumber) -> resultSet.getObject("thread_id", Long.class),
        targetId);
  }

  @Override
  public boolean workTargetExists(Long targetId) {
    tx.checkOpen();
    Objects.requireNonNull(targetId, "targetId");
    return Boolean.TRUE.equals(
        tx.queryForObject(
            "select exists (select 1 from local_execution where id = ?)", Boolean.class, targetId));
  }

  private Execution requireLockedTurn(Long id) {
    Objects.requireNonNull(id, "id");
    tx.requireLocked(LockKey.driver(id));
    return find(id)
        .orElseThrow(() -> new IllegalArgumentException("local turn " + id + " does not exist"));
  }

  private static Execution mapTurn(ResultSet resultSet, int rowNumber) throws SQLException {
    Long cursor = resultSet.getObject("event_cursor", Long.class);
    return new Execution(
        resultSet.getObject("id", Long.class),
        resultSet.getObject("session_id", Long.class),
        resultSet.getObject("thread_id", Long.class),
        resultSet.getObject("launch_entry_id", Long.class),
        resultSet.getObject("environment_id", Long.class),
        resultSet.getString("plan"),
        resultSet.getString("journal"),
        resultSet.getObject("daemon_instance_id", UUID.class),
        resultSet.getObject("route_generation", UUID.class),
        "ACCEPTED".equals(resultSet.getString("start_status")),
        resultSet.getString("stream_epoch"),
        cursor == null ? 0 : cursor,
        resultSet.getString("native_session_id"),
        resultSet.getObject("terminal_entry_id", Long.class),
        resultSet.getObject("last_turn_end_entry_id", Long.class),
        resultSet.getString("terminal_status"));
  }
}
