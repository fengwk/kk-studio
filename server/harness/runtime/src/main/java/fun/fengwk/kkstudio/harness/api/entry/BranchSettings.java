package fun.fengwk.kkstudio.harness.api.entry;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable branch settings: the Agent identity and an optional model override chosen by the user.
 */
public record BranchSettings(Long agentId, @Nullable ExecutionSelection execution) {

  public BranchSettings {
    agentId = Objects.requireNonNull(agentId, "agentId");
  }
}
