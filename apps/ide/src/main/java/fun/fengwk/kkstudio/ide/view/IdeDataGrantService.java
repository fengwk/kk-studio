package fun.fengwk.kkstudio.ide.view;

import com.google.protobuf.ByteString;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeP2pDTO;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/** Issues and revokes the per-view IDE data grant on the local READY Daemon route. */
@Component
public final class IdeDataGrantService {

  private final JdbcClient jdbc;
  private final EnvironmentDaemonServer server;
  private final DaemonGrantRegistry registry;
  private final SystemSettingsSnapshot settings;
  private final Set<UUID> revokedLoginSessions = ConcurrentHashMap.newKeySet();
  private final Set<DaemonGrantRegistry.Owner> knownOwners = ConcurrentHashMap.newKeySet();

  public IdeDataGrantService(
      JdbcClient jdbc, EnvironmentDaemonServer server, SystemSettingsSnapshot settings) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.server = Objects.requireNonNull(server, "server");
    this.registry = server.grantRegistry();
    this.settings = Objects.requireNonNull(settings, "settings");
  }

  public Target issue(
      DaemonConnectionIdentity identity,
      UUID userId,
      UUID loginSessionId,
      UUID viewId,
      long bindingEpoch,
      String subjectPublicKey) {
    if (loginSessionId == null || revokedLoginSessions.contains(loginSessionId)) {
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
    knownOwners.add(owner);
    registry.entries(identity.environmentId(), identity.daemonInstanceId()).stream()
        .filter(
            entry ->
                entry.grant().getKey().getStreamType().equals("ide-data")
                    && entry.grant().getKey().getReference().equals(viewId.toString())
                    && holderId.equals(entry.owner().holderId())
                    && !Arrays.equals(
                        entry.grant().getKey().getSubjectKey().toByteArray(), subjectKey))
        .map(DaemonGrantRegistry.Entry::owner)
        .distinct()
        .forEach(previous -> registry.setHolderPresent(previous, false));
    try {
      registry
          .revoke(
              identity.environmentId(),
              identity.daemonInstanceId(),
              entry ->
                  entry.grant().getKey().getStreamType().equals("ide-data")
                      && entry.grant().getKey().getReference().equals(viewId.toString())
                      && holderId.equals(entry.owner().holderId())
                      && !Arrays.equals(
                          entry.grant().getKey().getSubjectKey().toByteArray(), subjectKey))
          .toCompletableFuture()
          .join();
      registry
          .upsert(identity.environmentId(), identity.daemonInstanceId(), owner, grant)
          .toCompletableFuture()
          .join();
    } catch (CompletionException | IllegalStateException error) {
      throw DomainException.unavailable(
          "IDE_GRANT_UNAVAILABLE", "IDE data grant was not applied", error);
    }
    if (revokedLoginSessions.contains(loginSessionId)) {
      revokeView(identity, viewId, bindingEpoch);
      throw DomainException.unavailable(
          "IDE_GRANT_UNAVAILABLE", "browser login session ended during IDE grant issuance");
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
    List<DaemonGrantRegistry.Entry> currentEntries =
        registry.entries(identity.environmentId(), identity.daemonInstanceId());
    currentEntries.stream()
        .filter(entry -> matchesViewGrant(entry, viewId, bindingEpoch))
        .map(DaemonGrantRegistry.Entry::owner)
        .distinct()
        .filter(
            owner ->
                currentEntries.stream()
                    .noneMatch(
                        entry ->
                            matchesViewGrant(entry, viewId, null)
                                && entry.grant().getBindingEpoch() != bindingEpoch
                                && owner.equals(entry.owner())))
        .forEach(owner -> registry.setHolderPresent(owner, false));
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
      route =
          jdbc.sql(
                  """
            select daemon_instance_id, daemon_public_key
              from environment_connection
             where environment_id=:environmentId and status='READY'
               and lease_until > statement_timestamp()
            """)
              .param("environmentId", identity.environmentId().value())
              .query(
                  (rs, row) ->
                      new Route(
                          rs.getObject("daemon_instance_id", UUID.class).toString(),
                          rs.getBytes("daemon_public_key")))
              .optional()
              .orElseThrow(
                  () ->
                      DomainException.unavailable(
                          "DAEMON_NOT_READY", "IDE target Daemon is not READY"));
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

  public void revokeLoginSession(UUID loginSessionId) {
    Objects.requireNonNull(loginSessionId, "loginSessionId");
    revokedLoginSessions.add(loginSessionId);
    knownOwners.stream()
        .filter(owner -> loginSessionId.equals(owner.loginSessionId()))
        .forEach(owner -> registry.setHolderPresent(owner, false));
    RuntimeException failure = null;
    for (DaemonConnectionIdentity identity : server.readyConnectionIdentities()) {
      try {
        registry
            .revoke(
                identity.environmentId(),
                identity.daemonInstanceId(),
                entry -> loginSessionId.equals(entry.owner().loginSessionId()))
            .toCompletableFuture()
            .join();
      } catch (CompletionException | IllegalStateException error) {
        if (failure == null) {
          failure =
              DomainException.unavailable(
                  "IDE_GRANT_UNAVAILABLE", "IDE login session grant revocation failed", error);
        } else {
          failure.addSuppressed(error);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  public void markHolderAbsent(DaemonConnectionIdentity identity, UUID viewId) {
    UUID holderId = holderId(identity, viewId);
    knownOwners.stream()
        .filter(owner -> holderId.equals(owner.holderId()))
        .forEach(owner -> registry.setHolderPresent(owner, false));
  }

  public record Target(String daemonPublicKey, EnvironmentIdeP2pDTO p2p) {}

  record Route(String instanceId, byte[] daemonPublicKey) {}
}
