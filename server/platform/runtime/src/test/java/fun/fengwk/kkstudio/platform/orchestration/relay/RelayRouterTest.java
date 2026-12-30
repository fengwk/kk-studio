package fun.fengwk.kkstudio.platform.orchestration.relay;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RelayRouterTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void localRelayReleasesAfterBothFinsOrTargetReconnectWithoutReplay(boolean reconnect)
      throws Exception {
    Long userId = nextId();
    Daemon target =
        new Daemon(
            nextId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(target.environmentId())).thenReturn(target);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(target.environmentId())))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    var remote = mock(RelayNodeClient.class);
    var destination = mock(RelayTarget.class);
    var p2pSignals = mock(RelayP2pSignalService.class);
    var connections = new RelayConnections();

    try (MuxPair sourcePair = MuxPair.open();
        MuxPair targetPair = MuxPair.open()) {
      MuxStream targetStream = targetPair.client().open("relay", 1, new byte[0]);
      MuxStream targetInbound = targetPair.peer().accept();
      targetInbound.acknowledge(new byte[0]);
      var admission =
          new RelayTarget.RelayAdmission(
              target.environmentId(), target.instanceId(), userId, null, null);
      var released = new AtomicBoolean();
      var admitted = new RelayTarget.AdmissionResult(targetStream, null, () -> released.set(true));
      when(destination.openAcknowledged(admission)).thenReturn(admitted);
      RelayRouter router =
          new RelayRouter(grants, connections, nodes, remote, destination, p2pSignals);

      MuxStream sourceStream =
          sourcePair
              .peer()
              .open(
                  "relay",
                  1,
                  RelayOpen.newBuilder()
                      .setEnvironmentId(target.environmentId())
                      .setDaemonInstanceId(target.instanceId().toString())
                      .build()
                      .toByteArray());
      MuxStream incoming = sourcePair.client().accept();
      CompletableFuture<Void> serving =
          CompletableFuture.runAsync(
              () ->
                  router.serve(new BrowserSource(userId, UUID.randomUUID()), incoming, () -> true));

      assertArrayEquals(new byte[0], sourceStream.awaitAcknowledgment());
      assertArrayEquals(new byte[0], targetStream.parameters());
      byte[] payload = "relay bytes".getBytes(StandardCharsets.UTF_8);
      sourceStream.output().write(payload);
      assertArrayEquals(payload, targetInbound.input().readNBytes(payload.length));
      if (reconnect) {
        var replacement =
            new Daemon(
                target.environmentId(), UUID.randomUUID(), UUID.randomUUID(), target.publicKey());
        when(grants.readyDaemon(target.environmentId())).thenReturn(replacement);
        targetPair.peer().close();
        assertEquals(
            MuxException.CANCEL,
            assertThrows(MuxException.class, sourceStream.input()::read).code());
      } else {
        sourceStream.output().close();
        assertEquals(-1, targetInbound.input().read());
        targetInbound.output().write(payload);
        targetInbound.output().close();
        assertArrayEquals(payload, sourceStream.input().readAllBytes());
      }
      serving.get(5, TimeUnit.SECONDS);
      assertTrue(released.get());
      verify(destination).openAcknowledged(admission);
      verifyNoMoreInteractions(destination);
      verifyNoInteractions(remote);
    }
  }

  @Test
  void rejectsUnauthenticatedMalformedAndNonCanonicalRelayOpensBeforeRouting() throws Exception {
    var grants = mock(RelayGrants.class);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    var destination = mock(RelayTarget.class);
    var remote = mock(RelayNodeClient.class);
    var connections = mock(RelayConnections.class);
    RelayRouter router =
        new RelayRouter(
            grants, connections, nodes, remote, destination, mock(RelayP2pSignalService.class));
    Long environment = nextId();
    UUID instance = UUID.randomUUID();
    RelayOpen valid =
        RelayOpen.newBuilder()
            .setEnvironmentId(environment)
            .setDaemonInstanceId(instance.toString())
            .build();
    RelayOpen unknown =
        valid.toBuilder()
            .setUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                    .build())
            .build();

    assertRejected(router, valid.toByteArray(), false);
    assertRejected(router, new byte[0], true);
    assertRejected(router, new byte[513], true);
    assertRejected(router, new byte[] {(byte) 0xff}, true);
    assertRejected(router, unknown.toByteArray(), true);
    assertRejected(router, RelayOpen.getDefaultInstance().toByteArray(), true);
    assertRejected(router, valid.toBuilder().setEnvironmentId(-1).build().toByteArray(), true);
    assertRejected(
        router,
        valid.toBuilder()
            .setDaemonInstanceId(instance.toString().toUpperCase())
            .build()
            .toByteArray(),
        true);
    verifyNoInteractions(grants, nodes, destination, remote, connections);
  }

  @Test
  void refusesUnavailableChangedAndUnroutedTargetsBeforeOwnerAdmission() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    var remote = mock(RelayNodeClient.class);
    var destination = mock(RelayTarget.class);
    RelayRouter router = router(grants, nodes, remote, destination);

    when(grants.readyDaemon(environmentId)).thenReturn(null);
    assertRejected(router, open, true);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    assertRejected(router, open, true);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    when(nodes.route(new EnvironmentId(environmentId))).thenReturn(Optional.empty());
    assertRejected(router, open, true);
    verifyNoInteractions(destination, remote);
  }

  @Test
  void mapsLocalAdmissionRefusalsAndRefreshesOnceWhenLocalOwnerGoesOffline() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID localNode = UUID.randomUUID();
    UUID remoteNode = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(
            Optional.of(ClusterOwnerRoute.local(localNode)),
            Optional.of(ClusterOwnerRoute.remote(remoteNode)));
    var remote = mock(RelayNodeClient.class);
    var destination = mock(RelayTarget.class);
    RelayRouter router = router(grants, nodes, remote, destination);

    for (RelayTarget.AdmissionFailure failure :
        List.of(
            RelayTarget.AdmissionFailure.TARGET_CHANGED,
            RelayTarget.AdmissionFailure.UNAUTHORIZED)) {
      when(nodes.route(new EnvironmentId(environmentId)))
          .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
      when(destination.openAcknowledged(any()))
          .thenReturn(new RelayTarget.AdmissionResult(null, failure));
      assertRejected(router, open, true);
    }
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(
            Optional.of(ClusterOwnerRoute.local(localNode)),
            Optional.of(ClusterOwnerRoute.remote(remoteNode)));
    when(destination.openAcknowledged(any()))
        .thenReturn(
            new RelayTarget.AdmissionResult(null, RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE));
    when(remote.openAdmission(any(), any())).thenReturn(null);
    assertRejected(router, open, true);
    verify(remote).openAdmission(any(), any());
  }

  @Test
  void adaptsDaemonSourceIdentityAndHandlesTargetRefreshAndOpenFailures() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    Long sourceEnvironmentId = nextId();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    Daemon sourceDaemon =
        new Daemon(
            sourceEnvironmentId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId)).thenReturn(null);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    var remote = mock(RelayNodeClient.class);
    var destination = mock(RelayTarget.class);
    RelayRouter router = router(grants, nodes, remote, destination);
    MuxStream source = mock(MuxStream.class);
    when(source.parameters()).thenReturn(open);
    router.serve(new RelayTypes.DaemonSource(sourceDaemon), source, () -> true);
    verify(source).reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");

    UUID localNode = UUID.randomUUID();
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])),
            (Daemon) null);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    when(destination.openAcknowledged(any()))
        .thenReturn(
            new RelayTarget.AdmissionResult(null, RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE));
    MuxStream refreshStream = mock(MuxStream.class);
    when(refreshStream.parameters()).thenReturn(open);
    router.serve(new BrowserSource(nextId(), UUID.randomUUID()), refreshStream, () -> true);
    verify(refreshStream).reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");

    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    when(destination.openAcknowledged(any())).thenThrow(new IOException("downstream open failed"));
    MuxStream ioFailureStream = mock(MuxStream.class);
    when(ioFailureStream.parameters()).thenReturn(open);
    router.serve(new BrowserSource(nextId(), UUID.randomUUID()), ioFailureStream, () -> true);
    verify(ioFailureStream).reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
  }

  @Test
  void rejectsNonEmptyTargetAcknowledgementAndClosesTargetStream() throws Exception {
    // Exercise the real target handshake so cleanup and the source reset are both observable.
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID localNode = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    var target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var connections = mock(RelayConnections.class);
    var destination = spy(new RelayTarget(connections, grants, null, null, null));
    doReturn(new RelayTarget.RelayAuthorization(target, nextId(), null))
        .when(destination)
        .authorizeRelay(any());
    MuxStream targetStream = mock(MuxStream.class);
    when(targetStream.awaitAcknowledgment()).thenReturn(new byte[] {1});
    when(connections.openRelay(target)).thenReturn(targetStream);
    RelayRouter router = router(grants, nodes, mock(RelayNodeClient.class), destination);
    MuxStream source = mock(MuxStream.class);
    when(source.parameters()).thenReturn(open);

    router.serve(new BrowserSource(nextId(), UUID.randomUUID()), source, () -> true);

    verify(source).reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
    verify(targetStream).close();
  }

  @Test
  void retriesRemoteAdmissionOnceAfterOwnerRouteChanges() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID firstOwner = UUID.randomUUID();
    UUID secondOwner = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(
            Optional.of(ClusterOwnerRoute.remote(firstOwner)),
            Optional.of(ClusterOwnerRoute.remote(secondOwner)));
    RelayNodeClient remote = mock(RelayNodeClient.class);
    RelayRouter router = router(grants, nodes, remote, mock(RelayTarget.class));
    MuxStream source = mock(MuxStream.class);
    when(source.parameters()).thenReturn(open);
    BrowserSource browser = new BrowserSource(nextId(), UUID.randomUUID());

    var admission =
        new RelayTarget.RelayAdmission(environmentId, instanceId, browser.userId(), null, null);
    var first = ClusterOwnerRoute.remote(firstOwner);
    var second = ClusterOwnerRoute.remote(secondOwner);
    var rejected = mock(MuxException.class);
    when(rejected.code()).thenReturn(MuxException.UNAUTHORIZED);
    when(rejected.getMessage()).thenReturn("UNAUTHORIZED");
    when(remote.openAdmission(first, admission)).thenReturn(null);
    when(remote.openAdmission(second, admission)).thenThrow(rejected);

    router.serve(browser, source, () -> true);

    var order = inOrder(remote, source);
    order.verify(remote).openAdmission(first, admission);
    order.verify(remote).openAdmission(second, admission);
    order.verify(source).reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
    verifyNoMoreInteractions(remote);
  }

  @Test
  void refusesWhenRouteRefreshReturnsTheSameOwner() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID localNode = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var destination = mock(RelayTarget.class);
    when(destination.openAcknowledged(any()))
        .thenReturn(
            new RelayTarget.AdmissionResult(null, RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE));
    RelayRouter router = router(grants, nodes, mock(RelayNodeClient.class), destination);
    MuxStream source = mock(MuxStream.class);
    when(source.parameters()).thenReturn(open);

    router.serve(new BrowserSource(nextId(), UUID.randomUUID()), source, () -> true);

    verify(source).reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
    verify(destination).openAcknowledged(any());
  }

  @Test
  void rejectsChangedTargetDuringOneBoundedRouteRefresh() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID localNode = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])),
            new Daemon(
                environmentId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var destination = mock(RelayTarget.class);
    when(destination.openAcknowledged(any()))
        .thenReturn(
            new RelayTarget.AdmissionResult(null, RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE));
    RelayRouter router = router(grants, nodes, mock(RelayNodeClient.class), destination);
    MuxStream source = mock(MuxStream.class);
    when(source.parameters()).thenReturn(open);

    router.serve(new BrowserSource(nextId(), UUID.randomUUID()), source, () -> true);

    verify(source).reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
    verify(destination).openAcknowledged(any());
  }

  @Test
  void closesRemoteHopWhenSourceAuthenticationChangesBeforeAck() throws Exception {
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID remoteNode = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.remote(remoteNode)));
    var remote = mock(RelayNodeClient.class);
    RelayNodeClient.Hop hop = mock(RelayNodeClient.Hop.class);
    when(remote.openAdmission(any(), any())).thenReturn(hop);
    RelayRouter router = router(grants, nodes, remote, mock(RelayTarget.class));
    MuxStream source = mock(MuxStream.class);
    when(source.parameters()).thenReturn(open);
    AtomicInteger authChecks = new AtomicInteger();

    router.serve(
        new BrowserSource(nextId(), UUID.randomUUID()),
        source,
        () -> authChecks.getAndIncrement() == 0);

    verify(source).reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
    verify(hop).close();
  }

  @Test
  void mapsMuxRefusalsFromTheTargetOwnerBeforeAcknowledgingSource() throws Exception {
    // Explicit owner resets keep their protocol mappings through the shared handshake.
    Long environmentId = nextId();
    UUID instanceId = UUID.randomUUID();
    UUID localNode = UUID.randomUUID();
    var open =
        RelayOpen.newBuilder()
            .setEnvironmentId(environmentId)
            .setDaemonInstanceId(instanceId.toString())
            .build()
            .toByteArray();
    var target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var connections = mock(RelayConnections.class);
    var destination = spy(new RelayTarget(connections, grants, null, null, null));
    doReturn(new RelayTarget.RelayAuthorization(target, nextId(), null))
        .when(destination)
        .authorizeRelay(any());
    RelayRouter router = router(grants, nodes, mock(RelayNodeClient.class), destination);
    int[] codes = {
      MuxException.UNAUTHORIZED, MuxException.REFUSED_STREAM, MuxException.REFUSED_STREAM
    };
    String[] reasons = {"UNAUTHORIZED", "TARGET_CHANGED", "OTHER"};
    int[] expectedCodes = {
      MuxException.UNAUTHORIZED, MuxException.REFUSED_STREAM, MuxException.REFUSED_STREAM
    };
    String[] expectedReasons = {"UNAUTHORIZED", "TARGET_CHANGED", "TARGET_UNAVAILABLE"};

    for (int index = 0; index < codes.length; index++) {
      try (MuxPair targetPair = MuxPair.open()) {
        MuxStream targetStream = targetPair.client().open("relay", 1, new byte[0]);
        targetPair.peer().accept().reset(codes[index], reasons[index]);
        when(connections.openRelay(target)).thenReturn(targetStream);
        MuxStream source = mock(MuxStream.class);
        when(source.parameters()).thenReturn(open);

        router.serve(new BrowserSource(nextId(), UUID.randomUUID()), source, () -> true);

        verify(source).reset(expectedCodes[index], expectedReasons[index]);
      }
    }
  }

  @Test
  void wiresDaemonEventsTimersAndP2pDelegation() throws IOException {
    assertNotNull(new DaemonRelayConfiguration().relayConnections());
    ScheduledExecutorService timers = new DaemonRelayConfiguration().relayTimers();
    Long environmentId = nextId();
    Daemon daemon =
        new Daemon(
            environmentId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    Long receiptId = nextId();
    TempPublication publication = TempPublication.newBuilder().build();
    var destination = mock(RelayTarget.class);
    when(destination.register(daemon, publication)).thenReturn(receiptId);
    var connections = mock(RelayConnections.class);
    when(connections.isReady(daemon)).thenReturn(true);
    var signals = mock(RelayP2pSignalService.class);
    RelayRouter router =
        new RelayRouter(
            mock(RelayGrants.class),
            connections,
            mock(EnvironmentOwnerRoutes.class),
            mock(RelayNodeClient.class),
            destination,
            signals);

    assertEquals(receiptId, router.registerTemp(daemon, publication));
    MuxStream stream = mock(MuxStream.class);
    router.serveDaemon(daemon, stream);
    verify(connections).isReady(daemon);
    verify(stream).reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
    P2pSignal signal = P2pSignal.newBuilder().setSignalId(UUID.randomUUID().toString()).build();
    router.signalP2p(daemon, signal);
    Consumer<P2pSignal> reply = ignored -> {};
    BrowserSource browser = new BrowserSource(nextId(), UUID.randomUUID());
    UUID signalId = UUID.randomUUID();
    Long targetEnvironmentId = nextId();
    UUID targetInstanceId = UUID.randomUUID();
    String key = RelayTypes.encodePublicKey(new byte[32]);
    router.offerP2p(browser, signalId, targetEnvironmentId, targetInstanceId, key, "offer", reply);
    verify(signals).offerDaemon(daemon, signal);
    verify(signals)
        .offerBrowser(
            browser, signalId, targetEnvironmentId, targetInstanceId, key, "offer", reply);
    timers.shutdownNow();
  }

  private static RelayRouter router(
      RelayGrants grants,
      EnvironmentOwnerRoutes nodes,
      RelayNodeClient remote,
      RelayTarget destination) {
    return new RelayRouter(
        grants,
        mock(RelayConnections.class),
        nodes,
        remote,
        destination,
        mock(RelayP2pSignalService.class));
  }

  private static void assertRejected(RelayRouter router, byte[] parameters, boolean authenticated)
      throws Exception {
    MuxStream stream = mock(MuxStream.class);
    when(stream.parameters()).thenReturn(parameters);
    router.serve(new BrowserSource(nextId(), UUID.randomUUID()), stream, () -> authenticated);
    verify(stream).reset(anyInt(), anyString());
  }

  record MuxPair(MuxSession client, MuxSession peer) implements AutoCloseable {
    static MuxPair open() throws IOException {
      try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        Socket clientSocket = new Socket("127.0.0.1", listener.getLocalPort());
        Socket peerSocket = listener.accept();
        return new MuxPair(
            MuxSession.plaintext(carrier(clientSocket), true),
            MuxSession.plaintext(carrier(peerSocket), false));
      }
    }

    @Override
    public void close() {
      client.close();
      peer.close();
    }
  }

  private static MuxTransport carrier(Socket socket) throws IOException {
    InputStream input = socket.getInputStream();
    OutputStream output = socket.getOutputStream();
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return input;
      }

      @Override
      public OutputStream output() {
        return output;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }
}
