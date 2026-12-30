package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Execution facts frozen when an execution starts and reused unchanged by all its steps.
 *
 * <p>{@code delegationPath} holds the root Agent through the parent Agent for a delegated execution
 * and is empty otherwise.
 */
public record TurnIdentity(
    Long controlId,
    Long actorId,
    Long spaceId,
    AgentRef agent,
    @Nullable Placement placement,
    List<Long> delegationPath,
    long authorizationEpoch) {

  public TurnIdentity {
    if (controlId != null && controlId <= 0) {
      throw new IllegalArgumentException("controlId must be positive");
    }
    if (actorId != null && actorId <= 0) {
      throw new IllegalArgumentException("actorId must be positive");
    }
    if (spaceId != null && spaceId <= 0) {
      throw new IllegalArgumentException("spaceId must be positive");
    }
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
  public record AgentRef(Long agentId, Long ownerId, String driverId) {

    public AgentRef {
      if (agentId != null && agentId <= 0) {
        throw new IllegalArgumentException("agentId must be positive");
      }
      if (ownerId != null && ownerId <= 0) {
        throw new IllegalArgumentException("ownerId must be positive");
      }
      Objects.requireNonNull(agentId, "agentId");
      Objects.requireNonNull(ownerId, "ownerId");
      Objects.requireNonNull(driverId, "driverId");
    }
  }

  public record Placement(Long environmentId, Long environmentOwnerId, String cwd) {

    public Placement {
      if (environmentId != null && environmentId <= 0) {
        throw new IllegalArgumentException("environmentId must be positive");
      }
      if (environmentOwnerId != null && environmentOwnerId <= 0) {
        throw new IllegalArgumentException("environmentOwnerId must be positive");
      }
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(environmentOwnerId, "environmentOwnerId");
      Objects.requireNonNull(cwd, "cwd");
    }
  }
}
