package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Correlates local-turn control replies with the exact READY connection that sent them. */
final class DaemonLocalTurnCoordinator {
  private static final Duration MAX_TIMEOUT = Duration.ofMinutes(2);

  private static final class Pending {
    private final DaemonConnectionSession session;
    private final Long runId;
    private final CompletableFuture<LocalTurnResult> result = new CompletableFuture<>();

    private Pending(DaemonConnectionSession session, Long runId) {
      this.session = session;
      this.runId = runId;
    }
  }

  private final Object lock = new Object();
  private final Map<String, Pending> pending = new HashMap<>();

  CompletableFuture<LocalTurnResult> exchange(
      EnvironmentId environmentId,
      DaemonConnectionSession session,
      LocalTurnRouteIdentity expectedRoute,
      LocalTurnControl control,
      Duration timeout,
      DaemonLeaseStore leaseStore) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(expectedRoute, "expectedRoute");
    Objects.requireNonNull(control, "control");
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
      throw new IllegalArgumentException("timeout must be between 0 and 2 minutes");
    }
    LocalTurnRouteIdentity actual = routeIdentity(session);
    if (!expectedRoute.equals(actual) || !session.supports("local-agent") || !session.isCurrent()) {
      throw unavailable(environmentId);
    }
    requireHeldLease(environmentId, session, leaseStore);
    String requestId = control.getRequestId();
    if (requestId.isBlank()) {
      throw new IllegalArgumentException("local turn requestId must not be blank");
    }
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.LOCAL_TURN_CONTROL)
            .setEnvironmentId(environmentId.value())
            .setLocalTurnControl(control)
            .build();
    ControlProtocolCodec.validateBinary(envelope);
    Pending call = new Pending(session, control.hasRunId() ? control.getRunId() : null);
    session.stateLock().lock();
    try {
      if (!session.supports("local-agent")
          || !session.isCurrent()
          || !expectedRoute.equals(routeIdentity(session))) {
        throw unavailable(environmentId);
      }
      requireHeldLease(environmentId, session, leaseStore);
      synchronized (lock) {
        if (pending.putIfAbsent(requestId, call) != null) {
          throw new IllegalArgumentException("local turn requestId is already in flight");
        }
      }
      try {
        DaemonOfferResult offered = session.offerResult(envelope);
        if (offered != DaemonOfferResult.ACCEPTED) {
          remove(requestId, call);
          if (offered == DaemonOfferResult.BUSY) {
            throw new EnvironmentCapabilityBusyException(
                "daemon outbound queue is full for environment " + environmentId);
          }
          throw unavailable(environmentId);
        }
      } catch (RuntimeException error) {
        remove(requestId, call);
        throw error;
      }
    } finally {
      session.stateLock().unlock();
    }
    call.result.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
    call.result.whenComplete((result, error) -> remove(requestId, call));
    return call.result;
  }

  void handleResult(
      LocalTurnResult result, DaemonConnectionSession session, List<Runnable> deferred) {
    Pending call;
    synchronized (lock) {
      Pending candidate = pending.get(result.getRequestId());
      if (candidate != null
          && candidate.session == session
          && Objects.equals(candidate.runId, result.hasRunId() ? result.getRunId() : null)) {
        pending.remove(result.getRequestId());
        call = candidate;
      } else {
        call = null;
      }
    }
    if (call != null) {
      deferred.add(() -> call.result.complete(result));
    }
  }

  void failPending(DaemonConnectionSession session) {
    List<Pending> failed = new ArrayList<>();
    synchronized (lock) {
      Iterator<Map.Entry<String, Pending>> iterator = pending.entrySet().iterator();
      while (iterator.hasNext()) {
        Pending call = iterator.next().getValue();
        if (call.session == session) {
          iterator.remove();
          failed.add(call);
        }
      }
    }
    for (Pending call : failed) {
      call.result.completeExceptionally(
          new EnvironmentCapabilityUnavailableException(
              "daemon connection closed before local-turn reply"));
    }
  }

  private void remove(String requestId, Pending expected) {
    synchronized (lock) {
      pending.remove(requestId, expected);
    }
  }

  private static LocalTurnRouteIdentity routeIdentity(DaemonConnectionSession session) {
    return new LocalTurnRouteIdentity(
        session.environmentId().value(), session.daemonInstanceId(), session.routeGeneration());
  }

  private static void requireHeldLease(
      EnvironmentId environmentId, DaemonConnectionSession session, DaemonLeaseStore leaseStore) {
    boolean holdsReadyLease;
    try {
      holdsReadyLease = leaseStore.holdsReadyLease(environmentId, session.leaseToken());
    } catch (RuntimeException error) {
      throw new EnvironmentCapabilityUnavailableException(
          "database unavailable while resolving local-turn route", error);
    }
    if (!holdsReadyLease) {
      throw unavailable(environmentId);
    }
  }

  private static EnvironmentCapabilityUnavailableException unavailable(
      EnvironmentId environmentId) {
    return new EnvironmentCapabilityUnavailableException(
        "environment " + environmentId + " is not ready for local-turn control");
  }
}
