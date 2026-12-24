package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Execution facts frozen when an execution starts and reused unchanged by all its steps.
 *
 * <p>{@code acceptedHeadEntryId} is the history head at execution admission, not the head at an
 * appended input or subsequent step.
 */
public record TurnIdentity(
    UUID turnId,
    UUID actorId,
    AgentRef agent,
    Placement placement,
    String authorizationSource,
    UUID acceptedHeadEntryId,
    long authorizationEpoch) {

  public TurnIdentity {
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(agent, "agent");
    Objects.requireNonNull(authorizationSource, "authorizationSource");
    Objects.requireNonNull(acceptedHeadEntryId, "acceptedHeadEntryId");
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

  public record Placement(UUID environmentId, String cwd) {

    public Placement {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(cwd, "cwd");
    }
  }
}
