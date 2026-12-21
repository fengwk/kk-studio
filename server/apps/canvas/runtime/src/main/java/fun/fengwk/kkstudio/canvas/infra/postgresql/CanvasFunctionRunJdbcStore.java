package fun.fengwk.kkstudio.canvas.infra.postgresql;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code canvas_function_run} 的原子 SQL 入口。
 *
 * <p>Run 行只保存业务状态；调度与执行所有权在共享的 {@code durable_work}（target type {@code CANVAS_RUN}）。持有者的写入都以 {@link
 * #OWNED} 围栏：同一 lease token 在数据库时钟下仍有效，节点时钟不参与判断。
 */
@Repository
public class CanvasFunctionRunJdbcStore {

  /** 持有者写入的所有权围栏：本 Run 的 CANVAS_RUN Work 仍由 {@code :leaseToken} 持有且租约未过期。 */
  static final String OWNED =
      " exists (select 1 from durable_work w"
          + " where w.target_kind = 'CANVAS_RUN' and w.target_id = canvas_function_run.node_id"
          + " and w.lease_token = :leaseToken"
          + " and w.lease_until > date_trunc('milliseconds', statement_timestamp()))";

  private static final String COLUMNS =
      "(select canvas_id from canvas_node where id = canvas_function_run.node_id) as canvas_id, space_id, node_id, request_id, actor_user_id, actor_authorization_epoch, status, attempt, state, error, updated_at, created_at";

  /** {@code canvas_function_run} 行的唯一映射：claim/lease 语句复用同一投影，不定义第二份行形状。 */
  static final RowMapper<CanvasFunctionRunDO> ROW_MAPPER =
      (resultSet, rowNumber) -> {
        CanvasFunctionRunDO run = new CanvasFunctionRunDO();
        run.setNodeId(resultSet.getObject("node_id", UUID.class));
        run.setRequestId(resultSet.getObject("request_id", UUID.class));
        run.setActorUserId(resultSet.getObject("actor_user_id", UUID.class));
        run.setAuthorizationEpoch(resultSet.getLong("actor_authorization_epoch"));
        run.setStatus(resultSet.getString("status"));
        run.setAttempt(resultSet.getInt("attempt"));
        run.setStateJson(
            CanvasFunctionRunStateCodec.restoredState(
                resultSet.getString("state"),
                resultSet.getObject("canvas_id", UUID.class),
                resultSet.getObject("space_id", UUID.class),
                run.getNodeId(),
                run.getRequestId()));
        run.setError(resultSet.getString("error"));
        run.setUpdatedAt(resultSet.getObject("updated_at", OffsetDateTime.class));
        run.setCreatedAt(resultSet.getObject("created_at", OffsetDateTime.class));
        return run;
      };

  private final JdbcClient jdbc;

  public CanvasFunctionRunJdbcStore(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  public int insert(CanvasFunctionRunDO run) {
    return jdbc.sql(
            """
            insert into canvas_function_run (
                node_id, request_id, actor_user_id, actor_authorization_epoch, status, attempt, state, error, updated_at, created_at, space_id)
            values (
                :nodeId, :requestId, :actorUserId, :authorizationEpoch, :status, :attempt, cast(:stateJson as jsonb), :error,
                :updatedAt, :createdAt, :spaceId)
            """)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("actorUserId", run.getActorUserId())
        .param("authorizationEpoch", run.getAuthorizationEpoch())
        .param("spaceId", CanvasFunctionRunStateCodec.spaceId(run.getStateJson()))
        .param("status", run.getStatus())
        .param("attempt", run.getAttempt())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .param("createdAt", run.getCreatedAt())
        .update();
  }

  public Optional<CanvasFunctionRunDO> findByNodeId(UUID nodeId) {
    return jdbc.sql("select " + COLUMNS + " from canvas_function_run where node_id = :nodeId")
        .param("nodeId", nodeId)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<CanvasFunctionRunDO> findByNodeIdForUpdate(UUID nodeId) {
    return jdbc.sql(
            "select " + COLUMNS + " from canvas_function_run where node_id = :nodeId for update")
        .param("nodeId", nodeId)
        .query(ROW_MAPPER)
        .optional();
  }

  public boolean ownsRunningRequest(UUID canvasId, UUID nodeId, UUID requestId, UUID leaseToken) {
    return jdbc.sql(
            """
            select exists (
              select 1 from canvas_function_run
              join canvas_node n on n.id = canvas_function_run.node_id
              where n.canvas_id = :canvasId and canvas_function_run.node_id = :nodeId
                and canvas_function_run.request_id = :requestId
                and canvas_function_run.status = 'RUNNING'
                and """
                + OWNED
                + """
            )
            """)
        .param("canvasId", canvasId)
        .param("nodeId", nodeId)
        .param("requestId", requestId)
        .param("leaseToken", leaseToken)
        .query((resultSet, rowNumber) -> resultSet.getBoolean(1))
        .single();
  }

  /** 以数据库时钟判断 {@code leaseToken} 是否仍持有该 Run 的 CANVAS_RUN Work 租约。 */
  public boolean holdsLease(UUID nodeId, UUID leaseToken) {
    return jdbc.sql(
            "select exists (select 1 from canvas_function_run where node_id = :nodeId and "
                + OWNED
                + ")")
        .param("nodeId", nodeId)
        .param("leaseToken", leaseToken)
        .query((resultSet, rowNumber) -> resultSet.getBoolean(1))
        .single();
  }

  /** Active runs selected by their frozen actor and, when supplied, frozen authorization space. */
  public List<RevokedRunTarget> findRevokedRuns(UUID actorId, UUID spaceId) {
    return jdbc.sql(
            """
            select n.canvas_id, r.node_id, r.request_id
            from canvas_function_run r
            join canvas_node n on n.id = r.node_id
            where r.actor_user_id = :actorId
              and (cast(:spaceId as uuid) is null or r.space_id = cast(:spaceId as uuid))
              and r.status in ('READY', 'RUNNING', 'UNKNOWN')
            order by n.canvas_id, n.id
            """)
        .param("actorId", actorId)
        .param("spaceId", spaceId)
        .query(
            (row, index) ->
                new RevokedRunTarget(
                    row.getObject("canvas_id", UUID.class),
                    row.getObject("node_id", UUID.class),
                    row.getObject("request_id", UUID.class)))
        .list();
  }

  /** Resolve exact current Canvas requests for already selected prompt origins in one query. */
  public List<RevokedRunTarget> findRevokedPromptRuns(Collection<PluginPromptTaskOrigin> origins) {
    if (origins.isEmpty()) {
      return List.of();
    }
    List<PluginPromptTaskOrigin> keys = List.copyOf(origins);
    return jdbc.sql(
            """
            select n.canvas_id, r.node_id, r.request_id
            from unnest(:nodes, :requests) as k(node_id, request_id)
            join canvas_function_run r on r.node_id = k.node_id and r.request_id = k.request_id
            join canvas_node n on n.id = r.node_id
            where r.status in ('READY', 'RUNNING', 'UNKNOWN')
            order by n.canvas_id, r.node_id
            """)
        .param(
            "nodes",
            new SqlArrayValue(
                "uuid", keys.stream().map(PluginPromptTaskOrigin::nodeId).toArray(UUID[]::new)))
        .param(
            "requests",
            new SqlArrayValue(
                "uuid", keys.stream().map(PluginPromptTaskOrigin::requestId).toArray(UUID[]::new)))
        .query(
            (row, rowIndex) ->
                new RevokedRunTarget(
                    row.getObject("canvas_id", UUID.class),
                    row.getObject("node_id", UUID.class),
                    row.getObject("request_id", UUID.class)))
        .list();
  }

  public record RevokedRunTarget(UUID canvasId, UUID nodeId, UUID requestId) {}

  public List<CanvasFunctionRunDO> listByCanvas(UUID canvasId) {
    return jdbc.sql(
            """
            select n.canvas_id, r.space_id, r.node_id, r.request_id, r.actor_user_id, r.actor_authorization_epoch, r.status, r.attempt, r.state, r.error,
                   r.updated_at, r.created_at
            from canvas_function_run r
            join canvas_node n on n.id = r.node_id
            where n.canvas_id = :canvasId
            order by r.node_id
            """)
        .param("canvasId", canvasId)
        .query(ROW_MAPPER)
        .list();
  }

  public int replaceTerminalWithReady(CanvasFunctionRunDO run) {
    return jdbc.sql(
            """
            update canvas_function_run
            set space_id = :spaceId, request_id = :requestId, actor_user_id = :actorUserId, actor_authorization_epoch = :authorizationEpoch,
                status = :status, attempt = :attempt,
                state = cast(:stateJson as jsonb), error = :error, updated_at = :updatedAt,
                created_at = :createdAt
            where node_id = :nodeId and status in ('SUCCEEDED', 'FAILED', 'CANCELLED')
            """)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("actorUserId", run.getActorUserId())
        .param("authorizationEpoch", run.getAuthorizationEpoch())
        .param("spaceId", CanvasFunctionRunStateCodec.spaceId(run.getStateJson()))
        .param("status", run.getStatus())
        .param("attempt", run.getAttempt())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .param("createdAt", run.getCreatedAt())
        .update();
  }

  public int checkpoint(
      UUID nodeId, UUID requestId, UUID leaseToken, String stateJson, OffsetDateTime updatedAt) {
    return jdbc.sql(
            """
            update canvas_function_run
            set state = cast(:stateJson as jsonb), updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status = 'RUNNING'
              and """
                + OWNED)
        .param("nodeId", nodeId)
        .param("requestId", requestId)
        .param("leaseToken", leaseToken)
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(stateJson))
        .param("updatedAt", updatedAt)
        .update();
  }

  public int transitionTerminal(CanvasFunctionRunDO run, UUID leaseToken) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = :status, state = cast(:stateJson as jsonb),
                error = :error, updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status = 'RUNNING'
              and """
                + OWNED)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("status", run.getStatus())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .param("leaseToken", leaseToken)
        .update();
  }

  public int markUnknown(CanvasFunctionRunDO run, UUID leaseToken) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = 'UNKNOWN', state = cast(:stateJson as jsonb), error = :error,
                updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status = 'RUNNING'
              and """
                + OWNED)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .param("leaseToken", leaseToken)
        .update();
  }

  public int resumeUnknown(
      UUID nodeId, UUID requestId, String stateJson, OffsetDateTime updatedAt) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = 'READY', state = cast(:stateJson as jsonb), error = null,
                updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status = 'UNKNOWN'
            """)
        .param("nodeId", nodeId)
        .param("requestId", requestId)
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(stateJson))
        .param("updatedAt", updatedAt)
        .update();
  }

  public int resolveUnknownTerminal(CanvasFunctionRunDO run) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = :status, state = cast(:stateJson as jsonb), error = :error,
                updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status = 'UNKNOWN'
            """)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("status", run.getStatus())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .update();
  }

  public int stopActive(CanvasFunctionRunDO run) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = :status, state = cast(:stateJson as jsonb), error = :error,
                updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status in ('READY', 'RUNNING')
            """)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("status", run.getStatus())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .update();
  }

  /** Revocation stop deliberately leaves durable Work for the later post-Harness cleanup phase. */
  public int stopRevoked(CanvasFunctionRunDO run) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = :status, state = cast(:stateJson as jsonb), error = :error,
                updated_at = :updatedAt
            where node_id = :nodeId
              and request_id = :requestId
              and status in ('READY', 'RUNNING', 'UNKNOWN')
            """)
        .param("nodeId", run.getNodeId())
        .param("requestId", run.getRequestId())
        .param("status", run.getStatus())
        .param("stateJson", CanvasFunctionRunStateCodec.storedState(run.getStateJson()))
        .param("error", run.getError())
        .param("updatedAt", run.getUpdatedAt())
        .update();
  }

  /** 领取后开始新一次尝试：READY 或租约过期遗留的 RUNNING 进入 RUNNING 并递增 attempt；其余状态不写入。 */
  public Optional<CanvasFunctionRunDO> startAttempt(UUID nodeId, OffsetDateTime updatedAt) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = 'RUNNING', attempt = attempt + 1, updated_at = :updatedAt
            where node_id = :nodeId and status in ('READY', 'RUNNING')
            returning
            """
                + COLUMNS)
        .param("nodeId", nodeId)
        .param("updatedAt", updatedAt)
        .query(ROW_MAPPER)
        .optional();
  }

  /** 持有者归还 claim 时把 RUNNING 退回 READY，等待下一次领取。 */
  public int returnToReady(UUID nodeId, UUID leaseToken, OffsetDateTime updatedAt) {
    return jdbc.sql(
            """
            update canvas_function_run
            set status = 'READY', updated_at = :updatedAt
            where node_id = :nodeId
              and status = 'RUNNING'
              and """
                + OWNED)
        .param("nodeId", nodeId)
        .param("leaseToken", leaseToken)
        .param("updatedAt", updatedAt)
        .update();
  }

  public void deleteByNodeId(UUID nodeId) {
    jdbc.sql("delete from canvas_function_run where node_id = :nodeId")
        .param("nodeId", nodeId)
        .update();
  }
}
