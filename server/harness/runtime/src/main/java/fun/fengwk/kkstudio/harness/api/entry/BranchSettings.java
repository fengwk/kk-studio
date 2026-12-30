package fun.fengwk.kkstudio.harness.api.entry;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable branch settings: the Agent identity and an optional model override chosen by the user.
 */
public record BranchSettings(Long agentId, @Nullable ExecutionSelection execution) {

  public BranchSettings {
    if (agentId != null && agentId <= 0) {
      throw new IllegalArgumentException("agentId must be positive");
    }
    agentId = Objects.requireNonNull(agentId, "agentId");
  }
}
