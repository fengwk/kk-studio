package fun.fengwk.kkstudio.platform.harness.prompt;

import org.springframework.beans.factory.ObjectProvider;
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

  private final StudioUserLock users;
  private final SpaceRelations spaces;
  private final ObjectProvider<PluginPromptTaskOriginAccess> canvasOrigins;

  public PluginPromptTaskOriginResolver(
      StudioUserLock users,
      SpaceRelations spaces,
      ObjectProvider<PluginPromptTaskOriginAccess> canvasOrigins) {
    this.users = Objects.requireNonNull(users, "users");
    this.spaces = Objects.requireNonNull(spaces, "spaces");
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
}
