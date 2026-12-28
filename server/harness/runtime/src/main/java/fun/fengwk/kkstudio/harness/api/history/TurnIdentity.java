package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Execution facts frozen when an execution starts and reused unchanged by all its steps.
 *
 * <p>{@code delegationPath} holds the root Agent through the parent Agent for a delegated execution
 * and is empty otherwise.
 */
public record TurnIdentity(
    UUID controlId,
    UUID actorId,
    UUID spaceId,
    AgentRef agent,
    @Nullable Placement placement,
    List<UUID> delegationPath,
    long authorizationEpoch) {

  public TurnIdentity {
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(spaceId, "spaceId");
    Objects.requireNonNull(agent, "agent");
    Objects.requireNonNull(delegationPath, "delegationPath");
    delegationPath = List.copyOf(delegationPath);
  }

  /**
   * Stable identity references of the Agent executing a turn; configuration is read when needed.
   */
  public record AgentRef(UUID agentId, UUID ownerId, String driverId) {

    public AgentRef {
      Objects.requireNonNull(agentId, "agentId");
      Objects.requireNonNull(ownerId, "ownerId");
      Objects.requireNonNull(driverId, "driverId");
    }
  }

  public record Placement(UUID environmentId, UUID environmentOwnerId, String cwd) {

    public Placement {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(environmentOwnerId, "environmentOwnerId");
      Objects.requireNonNull(cwd, "cwd");
    }
  }
}
