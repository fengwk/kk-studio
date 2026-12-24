package fun.fengwk.kkstudio.platform.catalog.definition;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.catalog.model.Model;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Current Catalog Agent and selected model resolved into runtime objects without JSON snapshots.
 */
public record AgentRuntime(
    Agent agent,
    UUID ownerId,
    long version,
    Model model,
    String effectiveVariant,
    List<SubagentRuntime> subagents,
    @Nullable ExecutionSelection executionOverride) {

  public AgentRuntime {
    agent = Objects.requireNonNull(agent, "agent");
    ownerId = Objects.requireNonNull(ownerId, "ownerId");
    subagents = List.copyOf(Objects.requireNonNull(subagents, "subagents"));
  }

  public UUID agentId() {
    return agent.id();
  }

  public String driverId() {
    return agent.driver();
  }

  public String name() {
    return agent.name();
  }

  public TurnIdentity.AgentRef ref() {
    return new TurnIdentity.AgentRef(agent.id(), ownerId, agent.driver());
  }

  public record SubagentRuntime(
      UUID id, String name, String description, @Nullable UUID environmentId) {
    public SubagentRuntime {
      id = Objects.requireNonNull(id, "id");
      name = Objects.requireNonNull(name, "name");
    }
  }
}
