package fun.fengwk.kkstudio.web.daemon;

import com.google.protobuf.InvalidProtocolBufferException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Source;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Routes relay carriers through their target owner; only the target owner admits the source. */
@Component
@Slf4j
public final class RelayRouter {
  private final RelayGrants grants;
  private final RelayConnections connections;
  private final RelayTarget destination;
  private final ClusterNodeRegistry nodes;
  private final RelayNodeClient remote;
  private final RelayP2pSignalService p2pSignals;

  @Bean
  public static RelayConnections relayConnections() {
    return new RelayConnections();
  }

  @Bean(destroyMethod = "shutdownNow")
  public static ScheduledExecutorService relayTimers() {
    var scheduler =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("relay-timer").daemon(true).factory());
    scheduler.setRemoveOnCancelPolicy(true);
    return scheduler;
  }

  public RelayRouter(
      RelayGrants grants,
      RelayConnections connections,
      ClusterNodeRegistry nodes,
      RelayNodeClient remote,
      RelayTarget destination,
      RelayP2pSignalService p2pSignals) {
    this.grants = grants;
    this.connections = connections;
    this.destination = destination;
    this.nodes = nodes;
    this.remote = remote;
    this.p2pSignals = p2pSignals;
  }

  UUID registerTemp(Daemon authenticated, TempPublication report) {
    return destination.register(authenticated, report);
  }

  public void serveDaemon(Daemon source, MuxStream stream) {
    serve(new DaemonSource(source), stream, () -> connections.isReady(source));
  }

  public void serve(Source source, MuxStream stream, BooleanSupplier authenticated) {
    MuxTransport peer = null;
    boolean acknowledged = false;
    try {
      if (!authenticated.getAsBoolean()) {
        stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
        return;
      }
      byte[] parameters = stream.parameters();
      if (parameters.length == 0 || parameters.length > 512) {
        stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
        return;
      }
      RelayOpen open;
      try {
        open = RelayOpen.parseFrom(parameters);
      } catch (InvalidProtocolBufferException invalid) {
        stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
        return;
      }
      if (!open.getUnknownFields().asMap().isEmpty()) {
        stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
        return;
      }
      UUID environmentId = canonicalUuid(open.getEnvironmentId());
      UUID instanceId = canonicalUuid(open.getDaemonInstanceId());
      if (environmentId == null || instanceId == null) {
        stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
        return;
      }
      Daemon sourceDaemon = source instanceof DaemonSource daemon ? daemon.daemon() : null;
      RelayTarget.RelayAdmission admission =
          new RelayTarget.RelayAdmission(
              environmentId,
              instanceId,
              sourceDaemon == null ? ((BrowserSource) source).userId() : null,
              sourceDaemon == null ? null : sourceDaemon.environmentId(),
              sourceDaemon == null ? null : sourceDaemon.publicKey());
      Daemon current = grants.readyDaemon(environmentId);
      if (current == null) {
        stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
        return;
      }
      if (!current.instanceId().equals(instanceId)) {
        stream.reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
        return;
      }
      ClusterOwnerRoute route = nodes.route(new EnvironmentId(environmentId)).orElse(null);
      if (route == null) {
        stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
        return;
      }
      for (int attempt = 0; attempt < 2; attempt++) {
        if (route.local()) {
          RelayTarget.AdmissionResult result = destination.openRelay(admission);
          if (result.failure() != null) {
            if (result.failure() != RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE
                || attempt != 0) {
              resetAdmission(stream, result.failure());
              return;
            }
            route = refreshRoute(stream, environmentId, instanceId, route);
            if (route == null) {
              return;
            }
            continue;
          }
          peer = result;
          if (result.stream().awaitAcknowledgment().length != 0) {
            stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
            return;
          }
          break;
        }
        peer = remote.openAdmission(route, admission);
        if (peer != null) {
          break;
        }
        if (attempt != 0) {
          stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
          return;
        }
        route = refreshRoute(stream, environmentId, instanceId, route);
        if (route == null) {
          return;
        }
      }
      if (peer == null) {
        stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
        return;
      }
      if (!authenticated.getAsBoolean()) {
        stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
        return;
      }
      stream.acknowledge(new byte[0]);
      acknowledged = true;
      RelayBridge.run(stream, peer);
      peer = null;
    } catch (MuxException rejected) {
      if (!acknowledged) {
        try {
          resetMuxFailure(stream, rejected);
        } catch (IOException resetFailure) {
          rejected.addSuppressed(resetFailure);
          log.debug(
              "Unable to reset failed relay stream: {}", resetFailure.getClass().getSimpleName());
        }
      }
    } catch (IOException | RuntimeException failure) {
      if (!acknowledged) {
        try {
          stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
        } catch (IOException resetFailure) {
          failure.addSuppressed(resetFailure);
        }
      }
      log.debug("Relay admission failed: {}", failure.getClass().getSimpleName());
    } finally {
      if (peer != null) {
        RelayBridge.close(peer);
      }
      RelayBridge.close(stream);
    }
  }

  private ClusterOwnerRoute refreshRoute(
      MuxStream stream, UUID environmentId, UUID instanceId, ClusterOwnerRoute previous)
      throws IOException {
    Daemon current = grants.readyDaemon(environmentId);
    if (current == null) {
      stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
      return null;
    }
    if (!current.instanceId().equals(instanceId)) {
      stream.reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
      return null;
    }
    ClusterOwnerRoute refreshed = nodes.route(new EnvironmentId(environmentId)).orElse(null);
    if (refreshed == null || previous.equals(refreshed)) {
      stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
      return null;
    }
    return refreshed;
  }

  private static UUID canonicalUuid(String value) {
    try {
      UUID parsed = UUID.fromString(value);
      return parsed.toString().equals(value) ? parsed : null;
    } catch (IllegalArgumentException | NullPointerException invalid) {
      return null;
    }
  }

  private static void resetAdmission(MuxStream stream, RelayTarget.AdmissionFailure failure)
      throws IOException {
    switch (failure) {
      case TARGET_CHANGED -> stream.reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
      case TARGET_UNAVAILABLE -> stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
      case UNAUTHORIZED -> stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
    }
  }

  private static void resetMuxFailure(MuxStream stream, MuxException failure) throws IOException {
    if (failure.code() == MuxException.UNAUTHORIZED) {
      stream.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
    } else if (failure.code() == MuxException.REFUSED_STREAM
        && "TARGET_CHANGED".equals(failure.getMessage())) {
      stream.reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
    } else {
      stream.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
    }
  }

  void signalP2p(Daemon peer, P2pSignal signal) {
    p2pSignals.offerDaemon(peer, signal);
  }

  public void offerP2p(
      BrowserSource source,
      UUID signalId,
      UUID environmentId,
      UUID daemonInstanceId,
      String publicKey,
      String offer,
      Consumer<P2pSignal> reply) {
    p2pSignals.offerBrowser(
        source, signalId, environmentId, daemonInstanceId, publicKey, offer, reply);
  }
}
