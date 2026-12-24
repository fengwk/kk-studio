package fun.fengwk.kkstudio.harness.api.entry;

import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable branch settings: the Agent identity and an optional model override chosen by the user.
 */
public record BranchSettings(UUID agentId, @Nullable ExecutionSelection execution) {

  public BranchSettings {
    agentId = Objects.requireNonNull(agentId, "agentId");
  }

  /** Returns settings with the model override atomically replaced. */
  public BranchSettings withExecution(ExecutionSelection value) {
    return new BranchSettings(agentId, Objects.requireNonNull(value, "execution"));
  }
}
