package fun.fengwk.kkstudio.platform.plugin.prompt;

import java.util.Objects;
import java.util.UUID;

/**
 * Stable reference to the accepted Canvas Function operation that authorizes a plugin prompt task.
 */
public record PluginPromptTaskOrigin(UUID nodeId, UUID requestId) {

  public PluginPromptTaskOrigin {
    Objects.requireNonNull(nodeId, "nodeId");
    Objects.requireNonNull(requestId, "requestId");
  }
}
