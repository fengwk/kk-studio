package fun.fengwk.kkstudio.harness.api.entry;

import java.util.Objects;

/** Immutable settings snapshot for an Entry branch. */
public record BranchSettings(String agentName, ExecutionSelection execution) {

  public BranchSettings {
    agentName = CanonicalNames.requireName(agentName, "agentName");
    execution = Objects.requireNonNull(execution, "execution");
  }

  /** Returns a snapshot with only the agent reference replaced. */
  public BranchSettings withAgentName(String value) {
    return new BranchSettings(value, execution);
  }

  /** Returns a snapshot with the execution selection atomically replaced. */
  public BranchSettings withExecution(ExecutionSelection value) {
    return new BranchSettings(agentName, value);
  }
}
