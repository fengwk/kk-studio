package fun.fengwk.kkstudio.platform.orchestration.relay;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization.Publication;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Target-owner registry admission shared by local relay OPEN and authenticated cluster ingress. */
@Slf4j
final class RelayTarget {
  private final RelayConnections connections;
  private final RelayGrants grants;
  private final TempRelayAuthorization temp;
  private final ObjectProvider<EnvironmentDaemonServer> daemonServer;
  private final EnvironmentRepository environments;
  private final ConcurrentHashMap<MuxStream, RelayAdmission> activeRelays =
      new ConcurrentHashMap<>();
  private final AtomicBoolean revocationHookInstalled = new AtomicBoolean();

  @Autowired
  RelayTarget(
      RelayConnections connections,
      RelayGrants grants,
      TempRelayAuthorization temp,
      ObjectProvider<EnvironmentDaemonServer> daemonServer,
      EnvironmentRepository environments) {
    this.connections = connections;
    this.grants = grants;
    this.temp = temp;
    this.daemonServer = daemonServer;
    this.environments = environments;
  }

  record RelayAdmission(
      UUID environmentId,
      UUID daemonInstanceId,
      UUID sourceUserId,
      UUID sourceEnvironmentId,
      String sourceKey) {
    RelayAdmission {
      if (environmentId == null
          || daemonInstanceId == null
          || (sourceUserId == null && (sourceKey == null || sourceEnvironmentId == null))
          || (sourceUserId != null && sourceEnvironmentId != null)) {
        throw new IllegalArgumentException("Invalid relay admission request");
      }
      if (sourceKey != null) {
        RelayTypes.decodePublicKey(sourceKey);
      }
    }
  }

  enum AdmissionFailure {
    TARGET_CHANGED,
    TARGET_UNAVAILABLE,
    UNAUTHORIZED
  }

  record RelayAuthorization(Daemon target, UUID actor, AdmissionFailure failure) {}

  record AdmissionResult(
      MuxStream stream, AdmissionFailure failure, RelayAdmission admission, Runnable release)
      implements MuxTransport {
    AdmissionResult(MuxStream stream, AdmissionFailure failure) {
      this(stream, failure, null, () -> {});
    }

    AdmissionResult(MuxStream stream, AdmissionFailure failure, RelayAdmission admission) {
      this(stream, failure, admission, () -> {});
    }

    @Override
    public InputStream input() {
      return stream.input();
    }

    @Override
    public OutputStream output() {
      return stream.output();
    }

    @Override
    public void close() throws IOException {
      release.run();
      stream.close();
    }
  }

  /** Registry-backed relay authorization is evaluated only on the target owner node. */
  RelayAuthorization authorizeRelay(RelayAdmission request) {
    if (daemonServer == null || environments == null) {
      return new RelayAuthorization(null, null, AdmissionFailure.UNAUTHORIZED);
    }
    Daemon target = grants.readyDaemon(request.environmentId());
    if (target == null) {
      return new RelayAuthorization(null, null, AdmissionFailure.TARGET_UNAVAILABLE);
    }
    if (!target.instanceId().equals(request.daemonInstanceId())) {
      return new RelayAuthorization(null, null, AdmissionFailure.TARGET_CHANGED);
    }
    Environment targetEnvironment = environments.getById(request.environmentId());
    var registryOwner = daemonServer.getIfAvailable();
    if (targetEnvironment == null || registryOwner == null) {
      return new RelayAuthorization(null, null, AdmissionFailure.UNAUTHORIZED);
    }
    DaemonGrantRegistry registry = registryOwner.grantRegistry();
    installRevocationHook(registry);
    var matching = findConnectionGrant(registry, target.instanceId(), request);
    if (matching.isEmpty()) {
      return new RelayAuthorization(null, null, AdmissionFailure.UNAUTHORIZED);
    }
    UUID actor =
        request.sourceUserId() == null ? matching.get().owner().userId() : request.sourceUserId();
    if (actor == null) {
      return new RelayAuthorization(null, null, AdmissionFailure.UNAUTHORIZED);
    }
    return new RelayAuthorization(target, actor, null);
  }

  /** Admission and target OPEN happen only on the target Environment's owner node. */
  AdmissionResult openAcknowledged(RelayAdmission request) throws IOException {
    return openAcknowledged(request, RelayNodeClient.TIMEOUT);
  }

  AdmissionResult openAcknowledged(RelayAdmission request, Duration timeout) throws IOException {
    RelayAuthorization authorization = authorizeRelay(request);
    if (authorization.failure() != null) {
      return new AdmissionResult(null, authorization.failure());
    }
    Daemon target = authorization.target();
    MuxStream stream = connections.openRelay(target);
    if (stream == null) {
      return new AdmissionResult(null, AdmissionFailure.TARGET_UNAVAILABLE);
    }
    activeRelays.put(stream, request);
    AdmissionResult result =
        new AdmissionResult(stream, null, request, () -> activeRelays.remove(stream, request));
    RelayAuthorization current;
    try {
      current = authorizeRelay(request);
      if (current.failure() == null) {
        RelayNodeClient.awaitAck(stream, timeout);
        return result;
      }
    } catch (IOException | RuntimeException failure) {
      try {
        result.close();
      } catch (IOException | RuntimeException closeFailure) {
        if (closeFailure != failure) {
          failure.addSuppressed(closeFailure);
        }
      }
      throw failure;
    }
    result.close();
    return new AdmissionResult(null, current.failure());
  }

  private Optional<DaemonGrantRegistry.Entry> findConnectionGrant(
      DaemonGrantRegistry registry, UUID daemonInstanceId, RelayAdmission request) {
    return registry.find(
        new EnvironmentId(request.environmentId()),
        daemonInstanceId.toString(),
        entry ->
            entry.grant().getKey().getStreamType().isEmpty()
                && (request.sourceKey() != null
                    ? Arrays.equals(
                            entry.grant().getKey().getSubjectKey().toByteArray(),
                            RelayTypes.decodePublicKey(request.sourceKey()))
                        && (request.sourceUserId() == null
                            || request.sourceUserId().equals(entry.owner().userId()))
                    : request.sourceUserId().equals(entry.owner().userId())));
  }

  private void installRevocationHook(DaemonGrantRegistry registry) {
    if (revocationHookInstalled.compareAndSet(false, true)) {
      registry.addRevocationListener(entry -> closeRevokedRelays(registry, entry));
    }
  }

  private void closeRevokedRelays(DaemonGrantRegistry registry, DaemonGrantRegistry.Entry entry) {
    // Registry listeners may be dispatched while registry state is locked; all rechecks must run
    // off that callback path to avoid re-entering the registry under its lock.
    Thread.startVirtualThread(
        () -> {
          for (var active : activeRelays.entrySet()) {
            RelayAdmission admission = active.getValue();
            if (admission == null
                || !entry.environmentId().value().equals(admission.environmentId())
                || !entry.daemonInstanceId().equals(admission.daemonInstanceId().toString())
                || findConnectionGrant(registry, admission.daemonInstanceId(), admission)
                    .isPresent()) {
              continue;
            }
            if (!activeRelays.remove(active.getKey(), admission)) {
              continue;
            }
            try {
              active.getKey().close();
            } catch (IOException ignored) {
              // Revocation already closed or reset the relay stream.
            }
          }
        });
  }

  UUID register(Daemon authenticated, TempPublication report) {
    try {
      if (!grants.isCurrent(authenticated)) {
        return null;
      }
      return temp.register(
          authenticated,
          new Publication(
              UUID.fromString(report.getOperationId()),
              UUID.fromString(report.getManagedEntryId()),
              report.getFilename(),
              report.getMediaType(),
              report.getSizeBytes(),
              report.getSha256(),
              report.getRelativePath(),
              Instant.ofEpochMilli(report.getExpiresAtMs())));
    } catch (DomainException | IllegalArgumentException denied) {
      return null;
    } catch (RuntimeException failure) {
      log.warn("Temp receipt registration failed: {}", failure.getClass().getSimpleName());
      return null;
    }
  }
}
