package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Entry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Owner;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    final UUID id;
    try {
      id = UUID.fromString(payload);
    } catch (IllegalArgumentException invalid) {
      log.warn("Ignoring malformed browser grant revocation notification");
      return;
    }
    revoke(owner -> id.equals(owner.loginSessionId()));
  }

  private void reconcile() {
    var daemon = server.getIfAvailable();
    if (daemon != null) {
      var registry = daemon.grantRegistry();
      reconcile(registry, registry.entries());
    }
  }

  void reconcile(DaemonGrantRegistry registry, List<Entry> entries) {
    Map<UUID, Optional<Set<UUID>>> active = new HashMap<>();
    Set<Owner> unverified = new HashSet<>();
    revoke(
        registry,
        entries,
        owner -> {
          var sessions = active.computeIfAbsent(owner.userId(), this::readSessions);
          if (sessions.isEmpty()) {
            unverified.add(owner);
            return false;
          }
          return !sessions.get().contains(owner.loginSessionId());
        });
    unverified.forEach(owner -> registry.setHolderPresent(owner, false));
  }

  private Optional<Set<UUID>> readSessions(UUID user) {
    try {
      return Optional.of(accounts.activeLoginSessionIds(user));
    } catch (RuntimeException unavailable) {
      log.warn(
          "Browser grant login check failed userId={} type={}",
          user,
          unavailable.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private void revoke(Predicate<Owner> invalid) {
    var registry = server.getObject().grantRegistry();
    revoke(registry, registry.entries(), invalid);
  }

  private void revoke(DaemonGrantRegistry registry, List<Entry> entries, Predicate<Owner> invalid) {
    Set<Route> routes = new HashSet<>();
    Set<Owner> holders = new HashSet<>();
    for (var entry : entries) {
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
