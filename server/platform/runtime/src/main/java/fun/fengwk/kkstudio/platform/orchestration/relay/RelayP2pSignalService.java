package fun.fengwk.kkstudio.platform.orchestration.relay;

import com.google.protobuf.ByteString;
import org.springframework.beans.factory.annotation.Qualifier;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pNetwork;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Routes authorized P2P descriptions between the two owner nodes over typed Node RPC. */
final class RelayP2pSignalService {
  private static final Duration RPC_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration SIGNAL_TIMEOUT = Duration.ofSeconds(30);
  private static final int MAX_SDP_BYTES = 16_384;

  static final NodeRpc.Procedure<OfferRequest, Ack> OFFER =
      new NodeRpc.Procedure<>("relay-p2p.offer", OfferRequest.class, Ack.class, 20_000, 64);
  static final NodeRpc.Procedure<AnswerRequest, Ack> ANSWER =
      new NodeRpc.Procedure<>("relay-p2p.answer", AnswerRequest.class, Ack.class, 20_000, 64);

  record OfferRequest(RelayTarget.RelayAdmission admission, String signalId, String offer) {}

  record AnswerRequest(
      String signalId, UUID environmentId, UUID daemonInstanceId, String answer, String failure) {}

  record Ack(boolean accepted, String failure) {}

  private record PendingOffer(
      UUID targetNode, UUID environmentId, UUID daemonInstanceId, Consumer<P2pSignal> reply) {}

  private record ReceivedOffer(UUID sourceNode, Daemon target) {}

  private final UUID localNodeId;
  private final NodeRpc rpc;
  private final EnvironmentOwnerRoutes nodes;
  private final RelayTarget targetOwner;
  private final EnvironmentRepository environments;
  private final RelayConnections connections;
  private final SystemSettingsSnapshot settings;
  private final ScheduledExecutorService timers;
  private final ConcurrentHashMap<String, PendingOffer> pendingOffers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ReceivedOffer> receivedOffers = new ConcurrentHashMap<>();

  RelayP2pSignalService(
      @Qualifier("nodeInstanceId") UUID localNodeId,
      NodeRpc rpc,
      EnvironmentOwnerRoutes nodes,
      RelayTarget targetOwner,
      EnvironmentRepository environments,
      RelayConnections connections,
      SystemSettingsSnapshot settings,
      @Qualifier("relayTimers") ScheduledExecutorService timers) {
    this.localNodeId = localNodeId;
    this.rpc = rpc;
    this.nodes = nodes;
    this.targetOwner = targetOwner;
    this.environments = environments;
    this.connections = connections;
    this.settings = settings;
    this.timers = timers;
    rpc.register(OFFER, this::receiveOffer);
    rpc.register(ANSWER, this::receiveAnswer);
  }

  void offerBrowser(
      BrowserSource source,
      UUID signalId,
      UUID environmentId,
      UUID daemonInstanceId,
      String publicKey,
      String sdp,
      Consumer<P2pSignal> reply) {
    offer(
        new RelayTarget.RelayAdmission(
            environmentId, daemonInstanceId, source.userId(), null, publicKey),
        signalId,
        sdp,
        reply);
  }

  void offerDaemon(Daemon source, P2pSignal signal) {
    if (!signal.getUnknownFields().asMap().isEmpty()) {
      sendFailure(source, signal.getSignalId(), "UNAUTHORIZED");
      return;
    }
    if (!signal.hasOffer()) {
      answerFromDaemon(source, signal);
      return;
    }
    if (!signal.getPeerKey().isEmpty() || signal.hasNetwork()) {
      sendFailure(source, signal.getSignalId(), "UNAUTHORIZED");
      return;
    }
    UUID environmentId = Uuids.parseCanonicalOrNull(signal.getEnvironmentId());
    UUID daemonInstanceId = Uuids.parseCanonicalOrNull(signal.getDaemonInstanceId());
    if (environmentId == null || daemonInstanceId == null) {
      sendFailure(source, signal.getSignalId(), "UNAUTHORIZED");
      return;
    }
    offer(
        new RelayTarget.RelayAdmission(
            environmentId, daemonInstanceId, null, source.environmentId(), source.publicKey()),
        Uuids.parseCanonicalOrNull(signal.getSignalId()),
        signal.getOffer(),
        answer -> connections.signal(source, answer));
  }

  private void offer(
      RelayTarget.RelayAdmission admission, UUID signalId, String sdp, Consumer<P2pSignal> reply) {
    if (signalId == null
        || sdp == null
        || sdp.isBlank()
        || sdp.getBytes(StandardCharsets.UTF_8).length > MAX_SDP_BYTES) {
      if (signalId != null) {
        reply.accept(failure(signalId, "UNAUTHORIZED"));
      }
      return;
    }
    var route = nodes.route(new EnvironmentId(admission.environmentId())).orElse(null);
    if (route == null) {
      reply.accept(failure(signalId, "UNAVAILABLE"));
      return;
    }
    UUID targetNode = route.local() ? localNodeId : route.nodeInstanceId();
    PendingOffer pending =
        new PendingOffer(
            targetNode, admission.environmentId(), admission.daemonInstanceId(), reply);
    if (pendingOffers.putIfAbsent(signalId.toString(), pending) != null) {
      reply.accept(failure(signalId, "UNAUTHORIZED"));
      return;
    }
    timers.schedule(
        () -> {
          if (pendingOffers.remove(signalId.toString(), pending)) {
            reply.accept(failure(signalId, "UNAVAILABLE"));
          }
        },
        SIGNAL_TIMEOUT.toMillis(),
        TimeUnit.MILLISECONDS);
    Thread.startVirtualThread(
        () -> {
          Ack result;
          try {
            OfferRequest request = new OfferRequest(admission, signalId.toString(), sdp);
            result =
                route.local()
                    ? receiveOffer(localNodeId, request)
                    : rpc.call(route.nodeInstanceId(), OFFER, request, RPC_TIMEOUT);
          } catch (IOException | RuntimeException unavailable) {
            result = new Ack(false, "UNAVAILABLE");
          }
          if (!result.accepted()) {
            PendingOffer current = pendingOffers.remove(signalId.toString());
            if (current != null) {
              current
                  .reply()
                  .accept(
                      failure(
                          signalId, result.failure() == null ? "UNAVAILABLE" : result.failure()));
            }
          }
        });
  }

  private Ack receiveOffer(UUID sourceNode, OfferRequest request) {
    UUID signalId = Uuids.parseCanonicalOrNull(request.signalId());
    if (signalId == null
        || request.admission() == null
        || request.offer() == null
        || request.offer().isBlank()
        || request.offer().getBytes(StandardCharsets.UTF_8).length > MAX_SDP_BYTES) {
      return new Ack(false, "UNAUTHORIZED");
    }
    if (nodes
        .route(new EnvironmentId(request.admission().environmentId()))
        .filter(ClusterOwnerRoute::local)
        .isEmpty()) {
      return new Ack(false, "UNAVAILABLE");
    }
    RelayTarget.RelayAuthorization authorization = targetOwner.authorizeRelay(request.admission());
    if (authorization.failure() != null) {
      return new Ack(false, refusal(authorization.failure()));
    }
    if (!allowedByRelayOnlyPolicy(request.admission(), authorization)) {
      return new Ack(false, "UNAUTHORIZED");
    }
    byte[] key;
    try {
      key = RelayTypes.decodePublicKey(request.admission().sourceKey());
    } catch (IllegalArgumentException invalid) {
      return new Ack(false, "UNAUTHORIZED");
    }
    ReceivedOffer received = new ReceivedOffer(sourceNode, authorization.target());
    if (receivedOffers.putIfAbsent(signalId.toString(), received) != null) {
      return new Ack(false, "UNAUTHORIZED");
    }
    timers.schedule(
        () -> receivedOffers.remove(signalId.toString(), received),
        SIGNAL_TIMEOUT.toMillis(),
        TimeUnit.MILLISECONDS);
    var mux = settings.get().mux();
    P2pSignal forwarded =
        P2pSignal.newBuilder()
            .setSignalId(signalId.toString())
            .setOffer(request.offer())
            .setPeerKey(ByteString.copyFrom(key))
            .setNetwork(
                P2pNetwork.newBuilder()
                    .addAllStunUrls(mux.stunUrls())
                    .setDaemonUdpPort(mux.daemonUdpPort()))
            .build();
    if (!connections.signal(authorization.target(), forwarded)) {
      receivedOffers.remove(signalId.toString(), received);
      return new Ack(false, "UNAVAILABLE");
    }
    return new Ack(true, null);
  }

  private boolean allowedByRelayOnlyPolicy(
      RelayTarget.RelayAdmission admission, RelayTarget.RelayAuthorization authorization) {
    UUID actor = authorization.actor();
    if (actor == null) {
      return false;
    }
    Environment target = environments.getById(admission.environmentId());
    if (target == null || deniesRelayOnly(target, actor)) {
      return false;
    }
    if (admission.sourceEnvironmentId() == null) {
      return true;
    }
    Environment source = environments.getById(admission.sourceEnvironmentId());
    return source != null && !deniesRelayOnly(source, actor);
  }

  private boolean deniesRelayOnly(Environment environment, UUID actor) {
    return environment.isRelayOnly() && !actor.equals(environment.getOwnerUserId());
  }

  private void answerFromDaemon(Daemon daemon, P2pSignal signal) {
    UUID signalId = Uuids.parseCanonicalOrNull(signal.getSignalId());
    if (signalId == null
        || (!signal.hasAnswer() && !signal.hasFailure())
        || !signal.getEnvironmentId().isEmpty()
        || !signal.getDaemonInstanceId().isEmpty()
        || !signal.getPeerKey().isEmpty()
        || signal.hasNetwork()) {
      return;
    }
    ReceivedOffer received = receivedOffers.get(signalId.toString());
    if (received == null || !received.target().equals(daemon) || !connections.isReady(daemon)) {
      return;
    }
    var request =
        new AnswerRequest(
            signalId.toString(),
            daemon.environmentId(),
            daemon.instanceId(),
            signal.hasAnswer() ? signal.getAnswer() : null,
            signal.hasFailure() ? signal.getFailure() : null);
    Thread.startVirtualThread(
        () -> {
          if (!receivedOffers.remove(signalId.toString(), received)) {
            return;
          }
          if (received.sourceNode().equals(localNodeId)) {
            receiveAnswer(localNodeId, request);
          } else {
            try {
              rpc.call(received.sourceNode(), ANSWER, request, RPC_TIMEOUT);
            } catch (IOException ignored) {
              // The initiating connection already ended; no answer can be delivered.
            }
          }
        });
  }

  private Ack receiveAnswer(UUID targetNode, AnswerRequest request) {
    UUID signalId = Uuids.parseCanonicalOrNull(request.signalId());
    if (signalId == null
        || ((request.answer() == null) == (request.failure() == null))
        || (request.answer() != null
            && (request.answer().isBlank()
                || request.answer().getBytes(StandardCharsets.UTF_8).length > MAX_SDP_BYTES))
        || (request.failure() != null
            && (request.failure().isBlank()
                || request.failure().getBytes(StandardCharsets.UTF_8).length
                    > ControlProtocolValidator.MAX_P2P_FAILURE_BYTES))) {
      return new Ack(false, "UNAUTHORIZED");
    }
    PendingOffer pending = pendingOffers.get(signalId.toString());
    if (pending == null
        || !pending.targetNode().equals(targetNode)
        || !pending.environmentId().equals(request.environmentId())
        || !pending.daemonInstanceId().equals(request.daemonInstanceId())) {
      return new Ack(false, "UNAUTHORIZED");
    }
    if (!pendingOffers.remove(signalId.toString(), pending)) {
      return new Ack(false, "UNAUTHORIZED");
    }
    pending
        .reply()
        .accept(
            request.failure() == null
                ? P2pSignal.newBuilder()
                    .setSignalId(request.signalId())
                    .setAnswer(request.answer())
                    .build()
                : failure(signalId, request.failure()));
    return new Ack(true, null);
  }

  private void sendFailure(Daemon source, String signalIdText, String reason) {
    UUID signalId = Uuids.parseCanonicalOrNull(signalIdText);
    if (signalId != null) {
      connections.signal(source, failure(signalId, reason));
    }
  }

  private static String refusal(RelayTarget.AdmissionFailure failure) {
    return failure == RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE
        ? "UNAVAILABLE"
        : "UNAUTHORIZED";
  }

  private static P2pSignal failure(UUID signalId, String reason) {
    return P2pSignal.newBuilder().setSignalId(signalId.toString()).setFailure(reason).build();
  }
}
