package fun.fengwk.kkstudio.platform.daemon.localturn;

import java.util.Objects;
import java.util.UUID;

/** Identity and lease route generation of one READY daemon connection. */
public record LocalTurnRouteIdentity(
    UUID environmentId, String daemonInstanceId, UUID routeGeneration) {
  public LocalTurnRouteIdentity {
    environmentId = Objects.requireNonNull(environmentId, "environmentId");
    daemonInstanceId = Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    routeGeneration = Objects.requireNonNull(routeGeneration, "routeGeneration");
  }
}
