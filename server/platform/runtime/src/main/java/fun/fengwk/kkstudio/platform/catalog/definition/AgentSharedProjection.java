package fun.fengwk.kkstudio.platform.catalog.definition;

import java.util.UUID;

/** Minimal Agent directory fields exposed to an authorized space caller. */
public record AgentSharedProjection(
    UUID ownerId,
    UUID id,
    String name,
    String description,
    String driver,
    UUID environmentId,
    String runtime,
    String environmentName,
    Boolean environmentReady) {
  public record Key(UUID ownerId, UUID id) {}
}
