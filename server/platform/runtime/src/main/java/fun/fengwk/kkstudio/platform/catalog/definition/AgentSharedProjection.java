package fun.fengwk.kkstudio.platform.catalog.definition;

/** Minimal Agent directory fields exposed to an authorized space caller. */
public record AgentSharedProjection(
    Long ownerId,
    Long id,
    String name,
    String description,
    String driver,
    Long environmentId,
    String runtime,
    String environmentName,
    Boolean environmentReady) {
  public record Key(Long ownerId, Long id) {}
}
