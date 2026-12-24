package fun.fengwk.kkstudio.platform.harness.access;

import java.util.Objects;
import java.util.UUID;

/** Plugin configuration identity frozen by the accepted Canvas Function Run. */
public record PluginPromptTaskOriginBinding(
    UUID actorUserId,
    String pluginId,
    long configurationRevision,
    String configurationFingerprint,
    UUID spaceId) {

  public PluginPromptTaskOriginBinding {
    Objects.requireNonNull(actorUserId, "actorUserId");
    Objects.requireNonNull(spaceId, "spaceId");
    Objects.requireNonNull(pluginId, "pluginId");
    Objects.requireNonNull(configurationFingerprint, "configurationFingerprint");
    if (pluginId.isBlank()
        || configurationRevision < 0
        || !configurationFingerprint.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("invalid plugin prompt origin binding");
    }
  }
}
