package fun.fengwk.kkstudio.canvas.infra.platform;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.platform.harness.access.PluginPromptTaskOriginAccess;
import fun.fengwk.kkstudio.platform.harness.access.PluginPromptTaskOriginBinding;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.Objects;
import java.util.UUID;

/** Canvas JDBC adapter for resolving and locking persisted plugin prompt origins. */
public final class CanvasPluginPromptTaskOriginAccess implements PluginPromptTaskOriginAccess {

  private final JdbcClient jdbc;
  private final CanvasFunctionRunStateCodec stateCodec;

  public CanvasPluginPromptTaskOriginAccess(
      JdbcClient jdbc, CanvasFunctionRunStateCodec stateCodec) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.stateCodec = Objects.requireNonNull(stateCodec, "stateCodec");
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
  public PluginPromptTaskOriginBinding activeBinding(PluginPromptTaskOrigin origin) {
    Objects.requireNonNull(origin, "origin");
    return readActiveBinding(origin, false);
  }

  @Override
  public PluginPromptTaskOriginBinding lockActiveBinding(PluginPromptTaskOrigin origin) {
    Objects.requireNonNull(origin, "origin");
    lockCanvasDocumentNode(origin);
    return readActiveBinding(origin, true);
  }

  private PluginPromptTaskOriginBinding readActiveBinding(
      PluginPromptTaskOrigin origin, boolean forUpdate) {
    return jdbc.sql(
            "select actor_user_id, state, space_id, (select canvas_id from canvas_node where id = canvas_function_run.node_id) as canvas_id from canvas_function_run"
                + " where node_id = :nodeId and request_id = :requestId"
                + " and status in ('READY', 'RUNNING')"
                + (forUpdate ? " for update" : ""))
        .param("nodeId", origin.nodeId())
        .param("requestId", origin.requestId())
        .query(
            (row, index) -> {
              UUID actorUserId = row.getObject("actor_user_id", UUID.class);
              var frozen =
                  stateCodec.decode(
                      CanvasFunctionRunStateCodec.restoredState(
                          row.getString("state"),
                          row.getObject("canvas_id", UUID.class),
                          row.getObject("space_id", UUID.class),
                          origin.nodeId(),
                          origin.requestId()));
              if (!origin.nodeId().equals(frozen.nodeId())
                  || !origin.requestId().equals(frozen.requestId())
                  || frozen.binding().pluginId() == null) {
                throw unavailableOrigin();
              }
              return new PluginPromptTaskOriginBinding(
                  actorUserId,
                  frozen.binding().pluginId(),
                  frozen.binding().pluginConfigRevision(),
                  frozen.binding().pluginConfigFingerprint(),
                  frozen.spaceId());
            })
        .optional()
        .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
  }

  @Override
  public UUID lockAcceptedActor(PluginPromptTaskOrigin origin) {
    Objects.requireNonNull(origin, "origin");
    lockCanvasDocumentNode(origin);
    return jdbc.sql(
            "select actor_user_id from canvas_function_run"
                + " where node_id = :nodeId and request_id = :requestId for update")
        .param("nodeId", origin.nodeId())
        .param("requestId", origin.requestId())
        .query((row, index) -> row.getObject("actor_user_id", UUID.class))
        .optional()
        .orElseThrow(CanvasPluginPromptTaskOriginAccess::unavailableOrigin);
  }

  private void lockCanvasDocumentNode(PluginPromptTaskOrigin origin) {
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
  }

  private static IllegalStateException unavailableOrigin() {
    return new IllegalStateException("plugin prompt task origin is unavailable");
  }
}
