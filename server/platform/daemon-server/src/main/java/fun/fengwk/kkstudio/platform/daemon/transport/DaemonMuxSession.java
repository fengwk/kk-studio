package fun.fengwk.kkstudio.platform.daemon.transport;

import com.google.protobuf.InvalidProtocolBufferException;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.protocol.Register;
import fun.fengwk.kkstudio.platform.daemon.protocol.RegisterAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublicationResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSessions;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.PrivateKey;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/**
 * A daemon carrier owns one protected registration and independent management and business streams.
 */
public final class DaemonMuxSession {
  static final int CONTROL_TIMEOUT_SECONDS = 10;
  private static final byte[] EMPTY = new byte[0];

  private DaemonMuxSession() {}

  public static void run(
      MuxTransport carrier,
      PrivateKey studioKey,
      DaemonSessions sessions,
      EnvironmentId hintedEnvironment,
      ScheduledExecutorService timers,
      RelayConnections relays,
      RelayConnections.Incoming incoming,
      BiFunction<Daemon, TempPublication, Long> registerTemp,
      BiConsumer<Daemon, P2pSignal> p2pSignal,
      UUID deploymentId)
      throws IOException {
    Objects.requireNonNull(deploymentId, "deploymentId");
    UUID expectedGeneration = sessions.routeGeneration(hintedEnvironment).orElse(null);
    var closed = new CountDownLatch(1);
    MuxSession mux = MuxSession.respondNoise(new CloseTrackingCarrier(carrier, closed), studioKey);
    DaemonAdmission.Admitted admitted = null;
    boolean writerOwnsClose = false;
    try {
      DaemonRegistration registration =
          registration(mux.awaitAuthentication(), hintedEnvironment, expectedGeneration);
      DaemonAdmission result =
          registration == null
              ? new DaemonAdmission.Rejected()
              : sessions.admit(registration, mux::close);
      if (!(result instanceof DaemonAdmission.Admitted accepted)) {
        if (result instanceof DaemonAdmission.RetryLater) {
          mux.rejectAuthentication(MuxException.UNAVAILABLE);
        } else {
          mux.rejectAuthentication();
        }
        // The Mux writer owns closing the carrier after dispatching the rejection.
        writerOwnsClose = true;
        return;
      }
      admitted = accepted;
      mux.authenticate(
          RegisterAck.newBuilder()
              .setRouteGeneration(admitted.routeGeneration().toString())
              .setDeploymentId(deploymentId.toString())
              .build()
              .toByteArray());
      mux.awaitReady();
      var identity =
          new Daemon(
              hintedEnvironment.value(),
              registration.daemonInstanceId(),
              admitted.routeGeneration(),
              RelayTypes.encodePublicKey(registration.peerStatic()));
      runControl(
          mux,
          sessions,
          admitted,
          timers,
          closed,
          identity,
          relays,
          incoming,
          registerTemp,
          p2pSignal);
    } finally {
      if (!writerOwnsClose) {
        mux.close();
      }
      if (admitted != null) {
        sessions.abandon(admitted);
      }
    }
  }

  private static DaemonRegistration registration(
      MuxSession.AuthRequest auth, EnvironmentId hint, UUID expectedGeneration) {
    try {
      Register request = Register.parseFrom(auth.payload());
      if (request.getProtocolVersion() != ControlProtocolCodec.PROTOCOL_VERSION
          || !request.getUnknownFields().asMap().isEmpty()
          || !hint.value().equals(request.getEnvironmentId())) {
        return null;
      }
      UUID instance = Uuids.parseCanonicalOrNull(request.getDaemonInstanceId());
      if (instance == null) {
        return null;
      }
      return new DaemonRegistration(
          hint, request.getToken(), instance, auth.peerStatic(), expectedGeneration);
    } catch (InvalidProtocolBufferException | IllegalArgumentException error) {
      return null;
    }
  }

  private static void runControl(
      MuxSession mux,
      DaemonSessions sessions,
      DaemonAdmission.Admitted admitted,
      ScheduledExecutorService timers,
      CountDownLatch closed,
      Daemon relayIdentity,
      RelayConnections relays,
      RelayConnections.Incoming incoming,
      BiFunction<Daemon, TempPublication, Long> registerTemp,
      BiConsumer<Daemon, P2pSignal> p2pSignal)
      throws IOException {
    var deadline = timers.schedule(mux::close, CONTROL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    MuxStream control;
    try {
      control = acceptControl(mux);
      control.acknowledge(EMPTY);
    } finally {
      deadline.cancel(false);
    }
    var channel = new DaemonMuxControlChannel(mux, control, timers);
    DaemonConnectionIdentity identity =
        new DaemonConnectionIdentity(admitted.environmentId(), admitted.daemonInstanceId());
    DaemonSession session;
    var ide = new DaemonMuxIdeStreams(identity, mux, timers);
    try {
      session = sessions.open(admitted, channel, ide);
      ide.bind(session);
    } catch (RuntimeException error) {
      channel.close();
      throw error;
    }
    Runnable unregister =
        relays.register(
            relayIdentity,
            mux,
            session::isReady,
            signal ->
                channel.offer(
                        Envelope.newBuilder()
                            .setEnvironmentId(relayIdentity.environmentId())
                            .setMessageType(MessageType.P2P_SIGNAL)
                            .setP2PSignal(signal)
                            .build())
                    == DaemonOfferResult.ACCEPTED);
    Thread.startVirtualThread(() -> acceptPeerStreams(mux, session, relayIdentity, incoming));
    boolean capabilitiesStarted = false;
    MuxStream capabilities = null;
    try {
      for (; ; ) {
        byte[] body = MuxMessages.read(control.input(), ControlFraming.MAX_MESSAGE_BYTES);
        if (body == null) {
          break;
        }
        var envelope = ControlProtocolCodec.decodeBinary(body);
        if (!ControlProtocolCodec.isManagement(envelope.getMessageType())) {
          throw new ControlProtocolException("Business envelope on control stream");
        }
        if (envelope.getMessageType() == MessageType.P2P_SIGNAL) {
          if (!session.isReady()
              || !relayIdentity.environmentId().equals(envelope.getEnvironmentId())) {
            throw new ControlProtocolException("P2P signal requires the bound READY route");
          }
          p2pSignal.accept(relayIdentity, envelope.getP2PSignal());
        } else {
          session.receive(envelope);
          if (envelope.getMessageType() == MessageType.READY
              && session.isReady()
              && !capabilitiesStarted) {
            capabilitiesStarted = true;
            capabilities =
                DaemonMuxCapabilities.start(
                    mux,
                    timers,
                    session,
                    (business, writer) ->
                        receiveBusiness(session, writer, relayIdentity, registerTemp, business));
          }
        }
      }
      if (capabilities != null) {
        DaemonMuxCapabilities.reset(capabilities);
      }
      channel.drain();
      try {
        closed.await();
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted waiting for daemon drain", error);
      }
    } finally {
      unregister.run();
      session.closed();
    }
  }

  private static void receiveBusiness(
      DaemonSession session,
      DaemonMuxControlChannel channel,
      Daemon identity,
      BiFunction<Daemon, TempPublication, Long> registerTemp,
      Envelope envelope) {
    if (envelope.getMessageType() == MessageType.TEMP_PUBLICATION) {
      if (!identity.environmentId().equals(envelope.getEnvironmentId())) {
        throw new ControlProtocolException("Temp report requires the bound READY route");
      }
      var report = envelope.getTempPublication();
      Long receipt =
          EnvironmentCapabilityRegistry.supportsTempPublication(session::supports)
              ? registerTemp.apply(identity, report)
              : null;
      var response = TempPublicationResult.newBuilder().setRequestId(report.getRequestId());
      if (receipt != null) {
        response.setReceiptId(receipt);
      }
      if (channel.offer(
              Envelope.newBuilder()
                  .setEnvironmentId(envelope.getEnvironmentId())
                  .setMessageType(MessageType.TEMP_PUBLICATION_RESULT)
                  .setTempPublicationResult(response)
                  .build())
          != DaemonOfferResult.ACCEPTED) {
        throw new ControlProtocolException("Temp report response could not be queued");
      }
    } else {
      session.receive(envelope);
    }
  }

  private record CloseTrackingCarrier(MuxTransport delegate, CountDownLatch closed)
      implements MuxTransport {
    @Override
    public InputStream input() {
      return delegate.input();
    }

    @Override
    public OutputStream output() {
      return delegate.output();
    }

    @Override
    public void close() throws IOException {
      try {
        delegate.close();
      } finally {
        closed.countDown();
      }
    }
  }

  private static MuxStream acceptControl(MuxSession mux) throws IOException {
    for (; ; ) {
      MuxStream stream = mux.accept();
      if ("control".equals(stream.name()) && stream.parameters().length == 0) {
        return stream;
      }
      stream.reset(MuxException.REFUSED_STREAM, "control stream required");
    }
  }

  private static void acceptPeerStreams(
      MuxSession mux, DaemonSession session, Daemon identity, RelayConnections.Incoming incoming) {
    try {
      for (; ; ) {
        MuxStream stream = mux.accept();
        if ("relay".equals(stream.name())
            && EnvironmentCapabilityRegistry.hasRelayCapability(session::supports)) {
          Thread.startVirtualThread(() -> incoming.serve(identity, stream));
        } else {
          stream.reset(MuxException.REFUSED_STREAM, "stream unavailable");
        }
      }
    } catch (IOException ignored) {
      // Session ended or started draining.
    }
  }
}
