package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Client bound to the exact READY daemon route returned by the local route lookup. */
final class DaemonLocalTurnClient implements EnvironmentLocalTurnClient {
  private final EnvironmentId environmentId;
  private final DaemonConnectionSession session;
  private final LocalTurnRouteIdentity routeIdentity;
  private final DaemonLocalTurnCoordinator coordinator;
  private final DaemonLeaseStore leaseStore;

  DaemonLocalTurnClient(
      EnvironmentId environmentId,
      DaemonConnectionSession session,
      DaemonLocalTurnCoordinator coordinator,
      DaemonLeaseStore leaseStore) {
    this.environmentId = Objects.requireNonNull(environmentId, "environmentId");
    this.session = Objects.requireNonNull(session, "session");
    routeIdentity =
        new LocalTurnRouteIdentity(
            environmentId.value(), session.daemonInstanceId(), session.routeGeneration());
    this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    this.leaseStore = Objects.requireNonNull(leaseStore, "leaseStore");
  }

  @Override
  public LocalTurnRouteIdentity routeIdentity() {
    return routeIdentity;
  }

  @Override
  public CompletableFuture<LocalTurnResult> exchange(LocalTurnControl control, Duration timeout) {
    return coordinator.exchange(
        environmentId, session, routeIdentity, control, timeout, leaseStore);
  }

  @Override
  public AgentTurnSubscription subscribe(AgentTurnOpen open) throws IOException {
    Objects.requireNonNull(open, "open");
    if (!session.isReady()
        || !session.isCurrent()
        || !routeIdentity.equals(
            new LocalTurnRouteIdentity(
                environmentId.value(), session.daemonInstanceId(), session.routeGeneration()))
        || !(session.ide() instanceof EnvironmentAgentTurnStreams streams)) {
      throw new EnvironmentCapabilityUnavailableException(
          "environment " + environmentId + " is not ready for AgentTurn");
    }
    boolean holdsReadyLease;
    try {
      holdsReadyLease = leaseStore.holdsReadyLease(environmentId, session.leaseToken());
    } catch (RuntimeException error) {
      throw new EnvironmentCapabilityUnavailableException(
          "database unavailable while resolving AgentTurn route", error);
    }
    if (!holdsReadyLease) {
      throw new EnvironmentCapabilityUnavailableException(
          "environment " + environmentId + " has no ready route lease");
    }
    return streams.openAgentTurn(open);
  }
}
