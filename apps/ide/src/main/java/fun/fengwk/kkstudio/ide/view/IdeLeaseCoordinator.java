package fun.fengwk.kkstudio.ide.view;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.Snapshot;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.View;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owner-side lease renewal and authorization revocation for the current IDE bindings. */
public final class IdeLeaseCoordinator {

  private static final Logger log = LoggerFactory.getLogger(IdeLeaseCoordinator.class);
  private static final String CHAT_SPACE_ACCESS_TOPIC = "chat_space_access";

  private final IdeViewService ideViewService;
  private final IdeCommandTransport transport;
  private final IdeBrowserUseAccess browserUse;
  private final ChatSpaceAccess chatSpaceAccess;
  private final NotificationBus notifications;
  private final Executor executor;
  private final Map<EnvironmentId, AtomicBoolean> inFlight = new ConcurrentHashMap<>();
  private final Set<RevocationKey> revocationsInFlight = ConcurrentHashMap.newKeySet();

  public IdeLeaseCoordinator(
      IdeViewService ideViewService,
      IdeCommandTransport transport,
      IdeBrowserUseAccess browserUse,
      ChatSpaceAccess chatSpaceAccess,
      NotificationBus notifications,
      Executor executor) {
    this.ideViewService = Objects.requireNonNull(ideViewService, "ideViewService");
    this.transport = Objects.requireNonNull(transport, "transport");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
    this.notifications = Objects.requireNonNull(notifications, "notifications");
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  @PostConstruct
  void start() {
    notifications.subscribe(
        CHAT_SPACE_ACCESS_TOPIC, payload -> scheduleReview(null), this::scheduleReviewAll);
    notifications.subscribe(
        EnvironmentChangeNotifier.ARCHIVED_TOPIC,
        this::scheduleArchivedEnvironmentReview,
        this::scheduleReviewAll);
  }

  /** READY does not wait for a heartbeat to acquire and review the current owner's snapshot. */
  public void onEnvironmentReady(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    scheduleReview(environmentId);
  }

  /** A heartbeat round is only a lease opportunity; it is not a source of view state. */
  public void onHeartbeat(
      EnvironmentId environmentId, DaemonConnectionIdentity identity, Long ideLeaseRound) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(identity, "identity");
    if (ideLeaseRound == null) {
      return;
    }
    AtomicBoolean active = inFlight.computeIfAbsent(environmentId, ignored -> new AtomicBoolean());
    if (!active.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(
          () -> {
            try {
              renew(environmentId, identity, ideLeaseRound);
            } finally {
              active.set(false);
            }
          });
    } catch (RejectedExecutionException error) {
      active.set(false);
      log.warn(
          "IDE lease renewal rejected for environment {} round {}",
          environmentId,
          ideLeaseRound,
          error);
    }
  }

  private void renew(
      EnvironmentId environmentId, DaemonConnectionIdentity identity, long ideLeaseRound) {
    Snapshot snapshot = pullSnapshot(environmentId, identity, "lease round " + ideLeaseRound);
    if (snapshot == null) {
      return;
    }
    Map<Group, List<View>> groups = new LinkedHashMap<>();
    for (View view : snapshot.views()) {
      if (!renewable(view)) {
        continue;
      }
      UUID userId;
      try {
        userId = ideViewService.boundUser(identity, view.viewId(), view.bindingEpoch());
      } catch (RuntimeException error) {
        log.warn(
            "Unable to resolve IDE lease owner for environment {} view {}",
            environmentId,
            view.viewId(),
            error);
        continue;
      }
      groups
          .computeIfAbsent(
              new Group(view.eventNodeId(), view.connectionId(), view.browserSessionId(), userId),
              ignored -> new ArrayList<>())
          .add(view);
    }

    Map<AuthorizationScope, Boolean> authorization = new HashMap<>();
    Set<AuthorizationScope> authorizationFailures = new HashSet<>();
    List<View> bindings = new ArrayList<>();
    List<View> revoked = new ArrayList<>();
    for (Map.Entry<Group, List<View>> entry : groups.entrySet()) {
      Group group = entry.getKey();
      Optional<IdeBrowserUseAccess.Proofs> proofs = queryProofs(environmentId, group);
      if (proofs.isEmpty() || proofs.get().userId() == null) {
        continue;
      }
      for (View view : entry.getValue()) {
        UUID userId = proveAndConfirm(identity, environmentId, view, group.userId(), proofs.get());
        if (userId == null) {
          continue;
        }
        AuthorizationScope scope = new AuthorizationScope(userId, view.chatSpaceId());
        if (!authorization.containsKey(scope) && !authorizationFailures.contains(scope)) {
          try {
            authorization.put(
                scope,
                chatSpaceAccess.canUseEnv(userId, environmentId.value(), view.chatSpaceId()));
          } catch (RuntimeException error) {
            authorizationFailures.add(scope);
            log.warn(
                "IDE lease authorization check failed for environment {} user {}",
                environmentId,
                userId,
                error);
          }
        }
        if (authorizationFailures.contains(scope)) {
          continue;
        }
        if (!authorization.get(scope)) {
          revoked.add(view);
          continue;
        }
        bindings.add(view);
      }
    }

    if (!isCurrent(identity)) {
      return;
    }
    List<DaemonIdeLease.Binding> currentBindings =
        bindings.stream()
            .filter(view -> isCurrentOpenBinding(identity, view))
            .map(
                view ->
                    new DaemonIdeLease.Binding(
                        view.viewId(), view.browserSessionId(), view.bindingEpoch()))
            .toList();
    if (!isCurrent(identity)) {
      return;
    }
    try {
      transport.sendIdeLease(
          environmentId, identity, new DaemonIdeLease(ideLeaseRound, currentBindings));
    } catch (RuntimeException error) {
      log.warn(
          "IDE lease send failed for environment {} round {}", environmentId, ideLeaseRound, error);
    }
    // Cleanup for a denied binding must not delay renewal for unrelated ones.
    revoked.forEach(view -> revokeExact(identity, view));
  }

  private Optional<IdeBrowserUseAccess.Proofs> queryProofs(
      EnvironmentId environmentId, Group group) {
    try {
      return group.userId() != null
          ? browserUse.activeBoundProofs(
              group.eventNodeId(), group.connectionId(), group.browserSessionId(), group.userId())
          : browserUse.authenticatedBoundProofs(
              group.eventNodeId(), group.connectionId(), group.browserSessionId());
    } catch (RuntimeException error) {
      log.warn(
          "IDE lease proof query failed for environment {} event node {}",
          environmentId,
          group.eventNodeId(),
          error);
      return Optional.empty();
    }
  }

  /**
   * Remote proof precedes confirmation; confirmation and every side effect are fenced by current
   * snapshot state.
   */
  private UUID proveAndConfirm(
      DaemonConnectionIdentity identity,
      EnvironmentId environmentId,
      View view,
      UUID knownUser,
      IdeBrowserUseAccess.Proofs proofs) {
    UUID userId = proofs.userId();
    if (knownUser != null && !knownUser.equals(userId)) {
      return null;
    }
    if (!hasExactProof(proofs, environmentId, view, userId)) {
      return null;
    }
    try {
      View confirmed = ideViewService.confirmProvenUser(identity, view, userId);
      return confirmed != null && isCurrentOpenBinding(identity, confirmed) ? userId : null;
    } catch (RuntimeException error) {
      log.warn(
          "Unable to confirm IDE owner for environment {} view {}",
          environmentId,
          view.viewId(),
          error);
      return null;
    }
  }

  private void scheduleArchivedEnvironmentReview(String payload) {
    try {
      scheduleReview(EnvironmentId.parse(payload));
    } catch (IllegalArgumentException error) {
      log.warn("Ignoring malformed archived-environment notification", error);
    }
  }

  private void scheduleReviewAll() {
    scheduleReview(null);
  }

  private void scheduleReview(EnvironmentId environmentId) {
    try {
      executor.execute(() -> reviewReadyEnvironments(environmentId));
    } catch (RejectedExecutionException error) {
      log.warn("IDE access recheck rejected for environment {}", environmentId, error);
    }
  }

  private void reviewReadyEnvironments(EnvironmentId environmentId) {
    List<DaemonConnectionIdentity> identities;
    try {
      identities =
          environmentId == null
              ? transport.readyConnectionIdentities()
              : transport.connectionIdentity(environmentId).stream().toList();
    } catch (RuntimeException error) {
      log.warn("Unable to enumerate READY IDE environments for access recheck", error);
      return;
    }
    for (DaemonConnectionIdentity identity : identities) {
      reviewEnvironment(identity);
    }
  }

  private void reviewEnvironment(DaemonConnectionIdentity identity) {
    Snapshot snapshot = pullSnapshot(identity.environmentId(), identity, "access recheck");
    if (snapshot == null) {
      return;
    }
    for (View view : snapshot.views()) {
      if (view.state() != IdeViewState.OPEN || !isCurrentOpenBinding(identity, view)) {
        continue;
      }
      try {
        reviewBinding(identity, view);
      } catch (RuntimeException error) {
        log.warn(
            "IDE access recheck failed for environment {} view {}",
            identity.environmentId(),
            view.viewId(),
            error);
      }
    }
  }

  private Snapshot pullSnapshot(
      EnvironmentId environmentId, DaemonConnectionIdentity identity, String reason) {
    if (!isCurrent(identity)) {
      return null;
    }
    try {
      return ideViewService.leaseSnapshot(identity);
    } catch (RuntimeException error) {
      log.warn("IDE snapshot failed for environment {} during {}", environmentId, reason, error);
      return null;
    }
  }

  private void reviewBinding(DaemonConnectionIdentity identity, View view) {
    UUID userId = ideViewService.boundUser(identity, view.viewId(), view.bindingEpoch());
    if (userId == null) {
      Optional<IdeBrowserUseAccess.Proofs> proofs;
      try {
        proofs =
            browserUse.authenticatedBoundProofs(
                view.eventNodeId(), view.connectionId(), view.browserSessionId());
      } catch (RuntimeException error) {
        log.warn(
            "IDE access proof query failed for environment {} event node {}",
            identity.environmentId(),
            view.eventNodeId(),
            error);
        return;
      }
      if (proofs.isEmpty()) {
        return;
      }
      userId = proveAndConfirm(identity, identity.environmentId(), view, null, proofs.get());
    }
    if (userId == null || !isCurrentOpenBinding(identity, view)) {
      return;
    }
    final boolean authorized;
    try {
      authorized =
          chatSpaceAccess.canUseEnv(userId, identity.environmentId().value(), view.chatSpaceId());
    } catch (RuntimeException error) {
      log.warn(
          "IDE access authorization check failed for environment {} user {}",
          identity.environmentId(),
          userId,
          error);
      return;
    }
    if (!authorized && isCurrentOpenBinding(identity, view)) {
      revokeExact(identity, view);
    }
  }

  private void revokeExact(DaemonConnectionIdentity identity, View view) {
    RevocationKey key = new RevocationKey(identity, view.viewId(), view.bindingEpoch());
    if (!revocationsInFlight.add(key)) {
      return;
    }
    try {
      if (isCurrentOpenBinding(identity, view)) {
        ideViewService.revokeAccess(identity, view);
      }
    } catch (RuntimeException error) {
      log.warn(
          "IDE access revocation failed for environment {} view {}",
          identity.environmentId(),
          view.viewId(),
          error);
    } finally {
      revocationsInFlight.remove(key);
    }
  }

  private boolean isCurrentOpenBinding(DaemonConnectionIdentity identity, View view) {
    return isCurrent(identity)
        && view.state() == IdeViewState.OPEN
        && !view.bindingReleased()
        && ideViewService.isCurrentOpenBinding(identity, view);
  }

  private boolean isCurrent(DaemonConnectionIdentity identity) {
    return identity.equals(transport.connectionIdentity(identity.environmentId()).orElse(null));
  }

  private static boolean renewable(View view) {
    return view.state() == IdeViewState.OPEN && !view.bindingReleased();
  }

  private static boolean hasExactProof(
      IdeBrowserUseAccess.Proofs proofs, EnvironmentId environmentId, View view, UUID userId) {
    return proofs.views().stream()
        .anyMatch(
            proof ->
                proof.environmentId().equals(environmentId)
                    && proof.viewId().equals(view.viewId())
                    && proof.browserSessionId().equals(view.browserSessionId())
                    && proof.bindingEpoch() == view.bindingEpoch()
                    && userId.equals(proof.userId()));
  }

  private record Group(UUID eventNodeId, UUID connectionId, UUID browserSessionId, UUID userId) {}

  private record AuthorizationScope(UUID userId, UUID chatSpaceId) {}

  private record RevocationKey(DaemonConnectionIdentity identity, UUID viewId, long bindingEpoch) {}
}
