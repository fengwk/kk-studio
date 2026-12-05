package fun.fengwk.kkstudio.platform.harness.prompt;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.Objects;
import java.util.UUID;

/** Resolves plugin prompt authority only from the accepted Canvas operation and its persisted root. */
@Component
public final class PluginPromptTaskOriginResolver {

  private final JdbcClient jdbc;

  public PluginPromptTaskOriginResolver(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** Actor identity persisted when this exact Canvas request was accepted. */
  public UUID actor(PluginPromptTaskOrigin origin) {
    Objects.requireNonNull(origin, "origin");
    return jdbc.sql(
            "select actor_user_id from canvas_function_run"
                + " where node_id = :nodeId and request_id = :requestId")
        .param("nodeId", origin.nodeId())
        .param("requestId", origin.requestId())
        .query((row, index) -> row.getObject("actor_user_id", UUID.class))
        .optional()
        .orElseThrow(() -> new IllegalStateException("plugin prompt task origin is unavailable"));
  }

  /** Root head created by spawn before the acceptance preflight runs in the same transaction. */
  public UUID rootHead(UUID threadId, UUID sessionId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(sessionId, "sessionId");
    return jdbc.sql(
            "select head_entry_id from harness_thread"
                + " where id = :threadId and session_id = :sessionId")
        .param("threadId", threadId)
        .param("sessionId", sessionId)
        .query((row, index) -> row.getObject("head_entry_id", UUID.class))
        .single();
  }
}
