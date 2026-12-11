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
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Owner-side proof renewal and authorization revocation for the current IDE bindings. */
public final class IdeLeaseCoordinator {

  private static final Logger log = LoggerFactory.getLogger(IdeLeaseCoordinator.class);
  private static final String CHAT_SPACE_ACCESS_TOPIC = "chat_space_access";
  private static final String ACCOUNT_LOGOUT_TOPIC = "studio_account_logout";
  private static final ScheduledExecutorService PROOF_REVIEW_TIMER =
      Executors.newSingleThreadScheduledExecutor(
          task -> Thread.ofPlatform().daemon().name("ide-proof-review").unstarted(task));

  private final IdeViewService ideViewService;
  private final IdeCommandTransport transport;
  private final IdeBrowserUseAccess browserUse;
  private final ChatSpaceAccess chatSpaceAccess;
  private final IdeDataGrantService ideDataGrants;
  private final NotificationBus notifications;
  private final Executor executor;
  private final Set<RevocationKey> revocationsInFlight = ConcurrentHashMap.newKeySet();

  public IdeLeaseCoordinator(
      IdeViewService ideViewService,
      IdeCommandTransport transport,
      IdeBrowserUseAccess browserUse,
      ChatSpaceAccess chatSpaceAccess,
      NotificationBus notifications,
      Executor executor) {
    this(ideViewService, transport, browserUse, chatSpaceAccess, notifications, executor, null);
  }

  public IdeLeaseCoordinator(
      IdeViewService ideViewService,
      IdeCommandTransport transport,
      IdeBrowserUseAccess browserUse,
      ChatSpaceAccess chatSpaceAccess,
      NotificationBus notifications,
      Executor executor,
      IdeDataGrantService ideDataGrants) {
    this.ideViewService = Objects.requireNonNull(ideViewService, "ideViewService");
    this.transport = Objects.requireNonNull(transport, "transport");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
    this.ideDataGrants = ideDataGrants;
    this.notifications = Objects.requireNonNull(notifications, "notifications");
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  @PostConstruct
  void start() {
    notifications.subscribe(
        CHAT_SPACE_ACCESS_TOPIC, payload -> scheduleReview(null), this::scheduleReviewAll);
    notifications.subscribe(ACCOUNT_LOGOUT_TOPIC, this::scheduleLogoutRevocation, () -> {});
    notifications.subscribe(
        EnvironmentChangeNotifier.ARCHIVED_TOPIC,
        this::scheduleArchivedEnvironmentReview,
        this::scheduleReviewAll);
    PROOF_REVIEW_TIMER.scheduleWithFixedDelay(this::scheduleReviewAll, 60, 60, TimeUnit.SECONDS);
  }

  /** READY triggers an access review without waiting for a heartbeat. */
  public void onEnvironmentReady(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    scheduleReview(environmentId);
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

  private void scheduleLogoutRevocation(String payload) {
    final UUID loginSessionId;
    try {
      loginSessionId = UUID.fromString(payload);
    } catch (IllegalArgumentException error) {
      log.warn("Ignoring malformed login-session revocation notification");
      return;
    }
    if (ideDataGrants == null) {
      return;
    }
    try {
      executor.execute(
          () -> {
            try {
              ideDataGrants.revokeLoginSession(loginSessionId);
            } catch (RuntimeException error) {
              log.warn(
                  "IDE data grant revocation failed for login session {}: {}",
                  loginSessionId,
                  error.getClass().getSimpleName());
            }
          });
    } catch (RejectedExecutionException error) {
      log.warn("IDE login-session revocation rejected for {}", loginSessionId, error);
    }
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
      if (view.state() != IdeViewState.OPEN || view.bindingReleased()) {
        if (ideDataGrants != null) {
          ideDataGrants.revokeView(identity, view.viewId(), view.bindingEpoch());
        }
        continue;
      }
      if (!isCurrentOpenBinding(identity, view)) {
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
    UUID knownUser = ideViewService.boundUser(identity, view.viewId(), view.bindingEpoch());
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
      markHolderAbsent(identity, view);
      return;
    }
    UUID userId =
        proveAndConfirm(identity, identity.environmentId(), view, knownUser, proofs.get());
    if (userId == null || !isCurrentOpenBinding(identity, view)) {
      markHolderAbsent(identity, view);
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
      return;
    }
    if (ideDataGrants != null && isCurrentOpenBinding(identity, view)) {
      ideDataGrants.issue(
          identity,
          userId,
          proofs.get().loginSessionId(),
          view.viewId(),
          view.bindingEpoch(),
          proofs.get().publicKey());
    }
  }

  private void markHolderAbsent(DaemonConnectionIdentity identity, View view) {
    if (ideDataGrants != null && isCurrentOpenBinding(identity, view)) {
      ideDataGrants.markHolderAbsent(identity, view.viewId());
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

  private record RevocationKey(DaemonConnectionIdentity identity, UUID viewId, long bindingEpoch) {}
}
