package fun.fengwk.kkstudio.canvas.infra.platform;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.orchestration.PluginPromptTaskOriginAccess;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.Objects;
import java.util.UUID;

/** Canvas JDBC adapter for resolving and locking persisted plugin prompt origins. */
public final class CanvasPluginPromptTaskOriginAccess implements PluginPromptTaskOriginAccess {

  private final JdbcClient jdbc;

  public CanvasPluginPromptTaskOriginAccess(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  @Override
  public UUID actor(PluginPromptTaskOrigin origin) {
    Objects.requireNonNull(origin, "origin");
    return jdbc.sql(
            "select actor_user_id from canvas_function_run"
                + " where node_id = :nodeId and request_id = :requestId"
                + " and status in ('READY', 'RUNNING')")
        .param("nodeId", origin.nodeId())
        .param("requestId", origin.requestId())
        .query((row, index) -> row.getObject("actor_user_id", UUID.class))
        .optional()
        .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
  }

  @Override
  public UUID lockActiveActor(PluginPromptTaskOrigin origin) {
    return lockOrigin(origin, true);
  }

  @Override
  public UUID lockAcceptedActor(PluginPromptTaskOrigin origin) {
    return lockOrigin(origin, false);
  }

  private UUID lockOrigin(PluginPromptTaskOrigin origin, boolean activeOnly) {
    Objects.requireNonNull(origin, "origin");
    UUID canvasId =
        jdbc.sql("select canvas_id from canvas_node where id = :nodeId")
            .param("nodeId", origin.nodeId())
            .query(UUID.class)
            .optional()
            .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
    jdbc.sql("select id from canvas_document where id = :canvasId for update")
        .param("canvasId", canvasId)
        .query(UUID.class)
        .optional()
        .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
    jdbc.sql("select id from canvas_node where id = :nodeId and canvas_id = :canvasId for update")
        .param("nodeId", origin.nodeId())
        .param("canvasId", canvasId)
        .query(UUID.class)
        .optional()
        .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
    String statusClause = activeOnly ? " and status in ('READY', 'RUNNING')" : "";
    return jdbc.sql(
            "select actor_user_id from canvas_function_run"
                + " where node_id = :nodeId and request_id = :requestId"
                + statusClause
                + " for update")
        .param("nodeId", origin.nodeId())
        .param("requestId", origin.requestId())
        .query((row, index) -> row.getObject("actor_user_id", UUID.class))
        .optional()
        .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
  }

  private static IllegalStateException unavailableOrigin() {
    return new IllegalStateException("plugin prompt task origin is unavailable");
  }
}
