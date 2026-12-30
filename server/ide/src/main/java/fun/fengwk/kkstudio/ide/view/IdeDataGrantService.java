package fun.fengwk.kkstudio.ide.view;

import com.google.protobuf.ByteString;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeP2pDTO;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentReadyRoute;
import fun.fengwk.kkstudio.platform.orchestration.BrowserGrants;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/** Issues and revokes the per-view IDE data grant on the local READY Daemon route. */
@Component
public final class IdeDataGrantService {

  private final EnvironmentService environmentService;
  private final DaemonGrantRegistry registry;
  private final SystemSettingsSnapshot settings;
  private final BrowserGrants browserGrants;
  private final List<ReentrantLock> grantWrites =
      IntStream.range(0, 64).mapToObj(i -> new ReentrantLock()).toList();

  public IdeDataGrantService(
      EnvironmentService environmentService,
      EnvironmentDaemonServer server,
      SystemSettingsSnapshot settings,
      BrowserGrants browserGrants) {
    this.environmentService = Objects.requireNonNull(environmentService, "environmentService");
    this.registry = Objects.requireNonNull(server, "server").grantRegistry();
    this.settings = Objects.requireNonNull(settings, "settings");
    this.browserGrants = Objects.requireNonNull(browserGrants, "browserGrants");
  }

  public Target issue(
      DaemonConnectionIdentity identity,
      Long userId,
      UUID loginSessionId,
      UUID viewId,
      long bindingEpoch,
      String subjectPublicKey) {
    if (loginSessionId == null) {
      throw DomainException.unavailable(
          "IDE_GRANT_UNAVAILABLE", "browser login session cannot renew IDE data access");
    }
    byte[] subjectKey = decodePublicKey(subjectPublicKey);
    Route initialRoute = readyRoute(identity);
    var mux = settings.get().mux();
    EnvironmentIdeP2pDTO p2p =
        mux.stunUrls().isEmpty() ? null : new EnvironmentIdeP2pDTO(mux.stunUrls());
    GrantKey key =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(subjectKey))
            .setStreamType("ide-data")
            .setReference(viewId.toString())
            .build();
    Grant grant = Grant.newBuilder().setKey(key).setBindingEpoch(bindingEpoch).build();
    UUID holderId = holderId(identity, viewId);
    DaemonGrantRegistry.Owner owner =
        new DaemonGrantRegistry.Owner(userId, loginSessionId, holderId);
    try {
      browserGrants.issue(
          owner,
          () -> {
            // 登记仅在 ACK 后可见；同一视图的换绑和续租必须串行到 ACK。
            ReentrantLock lock =
                grantWrites.get(Math.floorMod(holderId.hashCode(), grantWrites.size()));
            lock.lock();
            try {
              var entries = registry.entries(identity.environmentId(), identity.daemonInstanceId());
              if (entries.stream()
                  .anyMatch(
                      entry ->
                          matchesViewGrant(entry, viewId, null)
                              && entry.grant().getBindingEpoch() > bindingEpoch)) {
                throw IdeProtocol.staleBinding("IDE data grant belongs to a newer binding");
              }
              Predicate<DaemonGrantRegistry.Entry> replaced =
                  entry ->
                      matchesViewGrant(entry, viewId, null)
                          && holderId.equals(entry.owner().holderId())
                          && userId.equals(entry.owner().userId())
                          && entry.grant().getBindingEpoch() <= bindingEpoch
                          && !entry.grant().getKey().getSubjectKey().equals(key.getSubjectKey());
              entries.stream()
                  .filter(replaced)
                  .map(DaemonGrantRegistry.Entry::owner)
                  .distinct()
                  .forEach(previous -> registry.setHolderPresent(previous, false));
              registry
                  .revoke(identity.environmentId(), identity.daemonInstanceId(), replaced)
                  .toCompletableFuture()
                  .join();
              registry
                  .upsert(identity.environmentId(), identity.daemonInstanceId(), owner, grant)
                  .toCompletableFuture()
                  .join();
            } finally {
              lock.unlock();
            }
          });
    } catch (CompletionException | IllegalStateException error) {
      throw DomainException.unavailable(
          "IDE_GRANT_UNAVAILABLE", "IDE data grant was not applied", error);
    } catch (DomainException error) {
      if ("TEMP_RELAY_DENIED".equals(error.reason())) {
        throw DomainException.unavailable(
            "IDE_GRANT_UNAVAILABLE", "browser login session cannot renew IDE data access", error);
      }
      throw error;
    }
    final Route currentRoute;
    try {
      currentRoute = readyRoute(identity);
    } catch (DomainException error) {
      registry.setHolderPresent(owner, false);
      throw error;
    }
    if (!Arrays.equals(initialRoute.daemonPublicKey(), currentRoute.daemonPublicKey())) {
      registry.setHolderPresent(owner, false);
      throw DomainException.unavailable("DAEMON_NOT_READY", "IDE target Daemon key changed");
    }
    return new Target(
        Base64.getUrlEncoder().withoutPadding().encodeToString(currentRoute.daemonPublicKey()),
        p2p);
  }

  public void revokeView(DaemonConnectionIdentity identity, UUID viewId, long bindingEpoch) {
    UUID holderId = holderId(identity, viewId);
    markHolderAbsent(identity, viewId, bindingEpoch);
    try {
      registry
          .revoke(
              identity.environmentId(),
              identity.daemonInstanceId(),
              entry ->
                  matchesViewGrant(entry, viewId, bindingEpoch)
                      && holderId.equals(entry.owner().holderId()))
          .toCompletableFuture()
          .join();
    } catch (CompletionException | IllegalStateException error) {
      throw DomainException.unavailable(
          "IDE_GRANT_UNAVAILABLE", "IDE data grant revocation failed", error);
    }
  }

  private Route readyRoute(DaemonConnectionIdentity identity) {
    Route route;
    try {
      EnvironmentReadyRoute readyRoute =
          environmentService
              .findReadyRoute(identity.environmentId())
              .orElseThrow(
                  () ->
                      DomainException.unavailable(
                          "DAEMON_NOT_READY", "IDE target Daemon is not READY"));
      route = new Route(readyRoute.daemonInstanceId().toString(), readyRoute.daemonPublicKey());
    } catch (DomainException error) {
      throw error;
    } catch (RuntimeException error) {
      throw DomainException.unavailable(
          "IDE_GRANT_UNAVAILABLE", "IDE target route could not be resolved", error);
    }
    if (!route.instanceId().equals(identity.daemonInstanceId())) {
      throw DomainException.unavailable("DAEMON_NOT_READY", "IDE target Daemon route changed");
    }
    if (route.daemonPublicKey() == null || route.daemonPublicKey().length != 32) {
      throw DomainException.unavailable("DAEMON_NOT_READY", "IDE target Daemon key is invalid");
    }
    return route;
  }

  private static byte[] decodePublicKey(String publicKey) {
    try {
      byte[] decoded = Base64.getUrlDecoder().decode(publicKey);
      if (decoded.length != 32
          || !Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(publicKey)) {
        throw new IllegalArgumentException("invalid key encoding");
      }
      return decoded;
    } catch (RuntimeException error) {
      throw DomainException.validation("publicKey", "IDE subject key is invalid");
    }
  }

  private static UUID holderId(DaemonConnectionIdentity identity, UUID viewId) {
    return UUID.nameUUIDFromBytes(
        (identity.environmentId() + ":" + viewId).getBytes(StandardCharsets.UTF_8));
  }

  private static boolean matchesViewGrant(
      DaemonGrantRegistry.Entry entry, UUID viewId, Long bindingEpoch) {
    return "ide-data".equals(entry.grant().getKey().getStreamType())
        && viewId.toString().equals(entry.grant().getKey().getReference())
        && (bindingEpoch == null || entry.grant().getBindingEpoch() == bindingEpoch);
  }

  public void markHolderAbsent(DaemonConnectionIdentity identity, UUID viewId, long bindingEpoch) {
    UUID holderId = holderId(identity, viewId);
    List<DaemonGrantRegistry.Entry> entries =
        registry.entries(identity.environmentId(), identity.daemonInstanceId());
    entries.stream()
        .filter(
            entry ->
                holderId.equals(entry.owner().holderId())
                    && matchesViewGrant(entry, viewId, bindingEpoch))
        .map(DaemonGrantRegistry.Entry::owner)
        .distinct()
        .filter(
            owner ->
                entries.stream()
                    .noneMatch(
                        entry ->
                            owner.equals(entry.owner())
                                && matchesViewGrant(entry, viewId, null)
                                && entry.grant().getBindingEpoch() != bindingEpoch))
        .forEach(owner -> registry.setHolderPresent(owner, false));
  }

  public record Target(String daemonPublicKey, EnvironmentIdeP2pDTO p2p) {}

  record Route(String instanceId, byte[] daemonPublicKey) {}
}
