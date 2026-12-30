package fun.fengwk.kkstudio.platform.catalog.definition;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.platform.catalog.model.Model;

import java.util.List;
import java.util.Objects;

/**
 * Current Catalog Agent and selected model resolved into runtime objects without JSON snapshots.
 */
public record AgentRuntime(
    Agent agent,
    Model model,
    String effectiveVariant,
    List<SubagentRuntime> subagents,
    @Nullable ExecutionSelection executionOverride) {

  public AgentRuntime {
    agent = Objects.requireNonNull(agent, "agent");
    subagents = List.copyOf(Objects.requireNonNull(subagents, "subagents"));
  }

  public Long agentId() {
    return agent.id();
  }

  public Long ownerId() {
    return agent.ownerUserId();
  }

  public String driverId() {
    return agent.driver();
  }

  public record SubagentRuntime(
      Long id, String name, String description, @Nullable Long environmentId) {
    public SubagentRuntime {
      id = Objects.requireNonNull(id, "id");
      name = Objects.requireNonNull(name, "name");
    }
  }
}
