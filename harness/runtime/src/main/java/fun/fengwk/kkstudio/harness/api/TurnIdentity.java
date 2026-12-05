package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;

import java.util.Objects;
import java.util.UUID;

/** Immutable execution facts supplied by the platform before the Harness lock is entered. */
public record TurnIdentity(
    UUID turnId,
    UUID actorId,
    AgentSnapshot agent,
    Placement placement,
    String authorizationSource,
    UUID acceptedHeadEntryId) {

  public TurnIdentity {
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(agent, "agent");
    Objects.requireNonNull(authorizationSource, "authorizationSource");
    Objects.requireNonNull(acceptedHeadEntryId, "acceptedHeadEntryId");
  }

  /** Parameters are an opaque, immutable serialization and must not contain credentials. */
  public record AgentSnapshot(
      UUID agentId,
      UUID ownerId,
      String version,
      String driverId,
      BranchSettings settings,
      String effectiveParameters) {

    public AgentSnapshot {
      Objects.requireNonNull(agentId, "agentId");
      Objects.requireNonNull(ownerId, "ownerId");
      Objects.requireNonNull(version, "version");
      Objects.requireNonNull(driverId, "driverId");
      Objects.requireNonNull(settings, "settings");
      Objects.requireNonNull(effectiveParameters, "effectiveParameters");
    }
  }

  public record Placement(UUID environmentId, String cwd) {

    public Placement {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(cwd, "cwd");
    }
  }
}
