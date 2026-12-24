package fun.fengwk.kkstudio.platform.harness.prompt;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.access.PluginPromptTaskOriginAccess;
import fun.fengwk.kkstudio.platform.harness.access.PluginPromptTaskOriginBinding;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.Objects;
import java.util.UUID;

/**
 * Resolves plugin prompt authority only from the accepted Canvas operation and its persisted root.
 */
@Component
public final class PluginPromptTaskOriginResolver {

  private final JdbcClient jdbc;

  private final StudioUserLock users;
  private final SpaceRelations spaces;

  private final ObjectProvider<PluginPromptTaskOriginAccess> canvasOrigins;

  public PluginPromptTaskOriginResolver(
      JdbcClient jdbc,
      StudioUserLock users,
      SpaceRelations spaces,
      ObjectProvider<PluginPromptTaskOriginAccess> canvasOrigins) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.users = users;
    this.spaces = spaces;
    this.canvasOrigins = Objects.requireNonNull(canvasOrigins, "canvasOrigins");
  }

  public void lockMembership(PluginPromptTaskOriginBinding binding) {
    UUID actor = binding.actorUserId();
    if (!users.shareEnabled(actor)
        || spaces.lockMembership(binding.spaceId(), actor, false).isEmpty()) {
      throw unavailableOrigin();
    }
  }

  /** Actor identity of this exact accepted operation, while it is active. */
  public UUID actor(PluginPromptTaskOrigin origin) {
    return canvasOrigins().actor(Objects.requireNonNull(origin, "origin"));
  }

  public PluginPromptTaskOriginBinding activeBinding(PluginPromptTaskOrigin origin) {
    return canvasOrigins().activeBinding(Objects.requireNonNull(origin, "origin"));
  }

  /** Lock and return the exact accepted Run's frozen plugin configuration identity. */
  public PluginPromptTaskOriginBinding lockActiveBinding(PluginPromptTaskOrigin origin) {
    return canvasOrigins().lockActiveBinding(Objects.requireNonNull(origin, "origin"));
  }

  /** Lock the exact accepted Canvas operation before stopping its deterministic Harness task. */
  public UUID lockAcceptedActor(PluginPromptTaskOrigin origin) {
    return canvasOrigins().lockAcceptedActor(Objects.requireNonNull(origin, "origin"));
  }

  private PluginPromptTaskOriginAccess canvasOrigins() {
    PluginPromptTaskOriginAccess access = canvasOrigins.getIfAvailable();
    if (access == null) {
      throw new IllegalStateException("Canvas plugin prompt origin access is unavailable");
    }
    return access;
  }

  private static IllegalStateException unavailableOrigin() {
    return new IllegalStateException("plugin prompt task origin is unavailable");
  }

  /** True only when the deterministic prompt-task root still exists. */
  public boolean taskExists(UUID taskId) {
    return jdbc.sql(
            "select exists (select 1 from harness_thread where id = :taskId"
                + " and root_thread_id = id and parent_thread_id is null and kind = 'PLUGIN_TASK')")
        .param("taskId", Objects.requireNonNull(taskId, "taskId"))
        .query(Boolean.class)
        .single();
  }

  public record AdmissionAnchor(UUID headEntryId, long authorizationEpoch) {}

  /** Root head created by spawn before the acceptance preflight runs in the same transaction. */
  public AdmissionAnchor admissionAnchor(UUID threadId, UUID sessionId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(sessionId, "sessionId");
    return jdbc.sql(
            "select head_entry_id, coalesce(pg_sequence_last_value('studio_authorization_epoch'), 0) as epoch"
                + " from harness_thread"
                + " where id = :threadId and session_id = :sessionId")
        .param("threadId", threadId)
        .param("sessionId", sessionId)
        .query(
            (row, index) ->
                new AdmissionAnchor(
                    row.getObject("head_entry_id", UUID.class), row.getLong("epoch")))
        .single();
  }
}
