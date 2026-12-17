package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Owner;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Owner-side login fence shared by browser file and IDE grants. Only the database owns login state.
 */
@Component
@Slf4j
public final class BrowserGrants {
  private record Route(EnvironmentId environmentId, String instanceId) {}

  private final StudioAccountService accounts;
  private final ObjectProvider<EnvironmentDaemonServer> server;

  public BrowserGrants(
      StudioAccountService accounts,
      ObjectProvider<EnvironmentDaemonServer> server,
      NotificationBus notifications) {
    this.accounts = accounts;
    this.server = server;
    notifications.subscribe(
        "studio_account_logout",
        payload -> Thread.startVirtualThread(() -> logout(payload)),
        () -> Thread.startVirtualThread(this::reconcile));
  }

  /** The notification can precede registry visibility, so read authority again after the ACK. */
  public void issue(Owner owner, Runnable apply) {
    if (owner.userId() == null || owner.loginSessionId() == null) {
      throw denied();
    }
    requireActive(owner);
    apply.run();
    requireActive(owner);
  }

  private void requireActive(Owner owner) {
    Set<UUID> active;
    try {
      active = accounts.activeLoginSessionIds(owner.userId());
    } catch (RuntimeException unavailable) {
      // A failed login check must not leave an unverified holder renewing indefinitely.
      server.getObject().grantRegistry().setHolderPresent(owner, false);
      throw unavailable;
    }
    if (!active.contains(owner.loginSessionId())) {
      revoke(
          candidate ->
              owner.userId().equals(candidate.userId())
                  && owner.loginSessionId().equals(candidate.loginSessionId()));
      throw denied();
    }
  }

  private void logout(String payload) {
    final UUID login;
    try {
      login = UUID.fromString(payload);
    } catch (IllegalArgumentException invalid) {
      log.warn("Ignoring malformed login revocation notification");
      return;
    }
    revoke(owner -> login.equals(owner.loginSessionId()));
  }

  private void reconcile() {
    Map<UUID, Set<UUID>> active = new HashMap<>();
    revoke(
        owner ->
            !active
                .computeIfAbsent(owner.userId(), accounts::activeLoginSessionIds)
                .contains(owner.loginSessionId()));
  }

  private void revoke(Predicate<Owner> invalid) {
    var registry = server.getObject().grantRegistry();
    Set<Route> routes = new HashSet<>();
    Set<Owner> holders = new HashSet<>();
    for (var entry : registry.entries()) {
      Owner owner = entry.owner();
      if (owner.loginSessionId() != null && invalid.test(owner)) {
        holders.add(owner);
        routes.add(new Route(entry.environmentId(), entry.daemonInstanceId()));
      }
    }
    holders.forEach(owner -> registry.setHolderPresent(owner, false));
    routes.forEach(
        route -> {
          try {
            registry
                .revoke(
                    route.environmentId(),
                    route.instanceId(),
                    entry -> holders.contains(entry.owner()))
                .whenComplete(
                    (ignored, failure) -> {
                      if (failure != null) {
                        log.warn("Browser grant revocation failed for {}", route, failure);
                      }
                    });
          } catch (IllegalStateException unavailable) {
            log.warn("Browser grant route no longer available: {}", route, unavailable);
          }
        });
  }

  private static DomainException denied() {
    return DomainException.forbidden("TEMP_RELAY_DENIED", "Browser login is no longer active");
  }
}
