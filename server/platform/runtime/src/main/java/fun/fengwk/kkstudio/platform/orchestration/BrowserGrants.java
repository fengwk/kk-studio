package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.GrantEligibility;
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
      StudioAccountService accounts, ObjectProvider<EnvironmentDaemonServer> server) {
    this.accounts = accounts;
    this.server = server;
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

  void logout(String payload) {
    final UUID id;
    try {
      id = UUID.fromString(payload);
    } catch (IllegalArgumentException invalid) {
      log.warn("Ignoring malformed browser grant revocation notification");
      return;
    }
    var daemon = server.getIfAvailable();
    if (daemon != null) {
      var registry = daemon.grantRegistry();
      revoke(
          registry,
          registry.entries(),
          owner -> id.equals(owner.loginSessionId()),
          new HashMap<>());
    }
  }

  void reconcile(
      DaemonGrantRegistry registry,
      List<Entry> entries,
      Map<UUID, Optional<GrantEligibility>> eligibility) {
    Map<Owner, Boolean> presence = new HashMap<>();
    revoke(
        registry,
        entries,
        owner -> {
          var account = eligibility.get(owner.userId());
          if (account == null) {
            return false; // Superseded by an account notification; retry with a fresh snapshot.
          }
          if (account.isEmpty()) {
            presence.put(owner, false);
            return false;
          }
          // Disabled accounts have already been handled by the registry, including pending grants.
          return account.get().enabled()
              && !account.get().activeLoginSessionIds().contains(owner.loginSessionId());
        },
        presence);
  }

  private void revoke(Predicate<Owner> invalid) {
    var registry = server.getObject().grantRegistry();
    revoke(registry, registry.entries(), invalid, new HashMap<>());
  }

  private void revoke(
      DaemonGrantRegistry registry,
      List<Entry> entries,
      Predicate<Owner> invalid,
      Map<Owner, Boolean> presence) {
    Set<Route> routes = new HashSet<>();
    Set<Owner> holders = new HashSet<>();
    for (var entry : entries) {
      Owner owner = entry.owner();
      if (owner.loginSessionId() != null && invalid.test(owner)) {
        holders.add(owner);
        presence.put(owner, false);
        routes.add(new Route(entry.environmentId(), entry.daemonInstanceId()));
      }
    }
    registry.setHoldersPresent(presence);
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
