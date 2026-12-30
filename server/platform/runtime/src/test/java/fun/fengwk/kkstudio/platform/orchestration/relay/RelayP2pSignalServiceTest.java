package fun.fengwk.kkstudio.platform.orchestration.relay;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

class RelayP2pSignalServiceTest {
  private static EnvironmentRepository environments() {
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    when(environments.getById(any()))
        .thenAnswer(
            invocation -> {
              Environment environment = new Environment();
              environment.setId(invocation.getArgument(0));
              return environment;
            });
    return environments;
  }

  @Test
  void forwardsAuthorizedBrowserOfferAndReturnsAnswerToBrowser() throws Exception {
    UUID localNode = UUID.randomUUID();
    Long environment = nextId();
    UUID instance = UUID.randomUUID();
    Long user = nextId();
    UUID signalId = UUID.randomUUID();
    String key = RelayTypes.encodePublicKey(new byte[32]);
    Daemon daemon =
        new Daemon(
            environment, instance, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var rpc = mock(NodeRpc.class);
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var target = mock(RelayTarget.class);
    when(target.authorizeRelay(any()))
        .thenReturn(new RelayTarget.RelayAuthorization(daemon, user, null));
    var connections = mock(RelayConnections.class);
    when(connections.signal(eq(daemon), any(P2pSignal.class))).thenReturn(true);
    when(connections.isReady(daemon)).thenReturn(true);
    var settings = mock(SystemSettingsSnapshot.class);
    var system = mock(SystemSettings.class);
    when(settings.get()).thenReturn(system);
    when(system.mux()).thenReturn(new SystemSettings.Mux(List.of("stun:stun.example:3478"), 40000));
    var forwarded = new CompletableFuture<P2pSignal>();
    doAnswer(
            invocation -> {
              forwarded.complete(invocation.getArgument(1));
              return true;
            })
        .when(connections)
        .signal(eq(daemon), any(P2pSignal.class));
    var answer = new CompletableFuture<P2pSignal>();
    var service =
        new RelayP2pSignalService(
            localNode,
            rpc,
            routes,
            target,
            environments(),
            connections,
            settings,
            mock(ScheduledExecutorService.class));

    service.offerBrowser(
        new BrowserSource(user, UUID.randomUUID()),
        signalId,
        environment,
        instance,
        key,
        "offer-sdp",
        answer::complete);

    P2pSignal received = forwarded.get(5, TimeUnit.SECONDS);
    assertEquals(signalId.toString(), received.getSignalId());
    assertEquals("offer-sdp", received.getOffer());
    assertEquals(32, received.getPeerKey().size());
    assertEquals(List.of("stun:stun.example:3478"), received.getNetwork().getStunUrlsList());
    assertEquals(40000, received.getNetwork().getDaemonUdpPort());
    service.offerDaemon(
        daemon,
        P2pSignal.newBuilder().setSignalId(signalId.toString()).setAnswer("answer-sdp").build());
    assertTrue(answer.get(5, TimeUnit.SECONDS).hasAnswer());
    assertEquals("answer-sdp", answer.get(5, TimeUnit.SECONDS).getAnswer());
  }

  @Test
  void forwardsDaemonOfferUsingItsRegisteredKeyAndReturnsAnswerToItsControl() throws Exception {
    UUID localNode = UUID.randomUUID();
    Long targetEnvironment = nextId();
    UUID targetInstance = UUID.randomUUID();
    String sourceKey = RelayTypes.encodePublicKey(new byte[32]);
    String targetKey = RelayTypes.encodePublicKey(new byte[32]);
    Daemon source = new Daemon(nextId(), UUID.randomUUID(), UUID.randomUUID(), sourceKey);
    Daemon target = new Daemon(targetEnvironment, targetInstance, UUID.randomUUID(), targetKey);
    UUID signalId = UUID.randomUUID();
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(new EnvironmentId(targetEnvironment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var targetOwner = mock(RelayTarget.class);
    when(targetOwner.authorizeRelay(any()))
        .thenReturn(new RelayTarget.RelayAuthorization(target, nextId(), null));
    var connections = mock(RelayConnections.class);
    when(connections.isReady(target)).thenReturn(true);
    var forwarded = new CompletableFuture<P2pSignal>();
    var returned = new CompletableFuture<P2pSignal>();
    doAnswer(
            invocation -> {
              Daemon destination = invocation.getArgument(0);
              P2pSignal message = invocation.getArgument(1);
              (destination.equals(target) ? forwarded : returned).complete(message);
              return true;
            })
        .when(connections)
        .signal(any(Daemon.class), any(P2pSignal.class));
    var settings = mock(SystemSettingsSnapshot.class);
    var system = mock(SystemSettings.class);
    when(settings.get()).thenReturn(system);
    when(system.mux()).thenReturn(new SystemSettings.Mux(List.of(), 0));
    var service =
        new RelayP2pSignalService(
            localNode,
            mock(NodeRpc.class),
            routes,
            targetOwner,
            environments(),
            connections,
            settings,
            mock(ScheduledExecutorService.class));

    service.offerDaemon(
        source,
        P2pSignal.newBuilder()
            .setSignalId(signalId.toString())
            .setOffer("offer-sdp")
            .setEnvironmentId(targetEnvironment)
            .setDaemonInstanceId(targetInstance.toString())
            .build());

    P2pSignal toTarget = forwarded.get(5, TimeUnit.SECONDS);
    assertEquals("offer-sdp", toTarget.getOffer());
    assertEquals(32, toTarget.getPeerKey().size());
    service.offerDaemon(
        target,
        P2pSignal.newBuilder().setSignalId(signalId.toString()).setAnswer("answer-sdp").build());
    P2pSignal toSource = returned.get(5, TimeUnit.SECONDS);
    assertEquals("answer-sdp", toSource.getAnswer());
  }

  @Test
  void sendsRemoteOwnerOffersOverTheTypedNodeRpcProcedure() throws Exception {
    UUID localNode = UUID.randomUUID();
    UUID targetNode = UUID.randomUUID();
    Long environment = nextId();
    UUID instance = UUID.randomUUID();
    UUID signalId = UUID.randomUUID();
    var route = ClusterOwnerRoute.remote(targetNode);
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(new EnvironmentId(environment))).thenReturn(Optional.of(route));
    var rpc = mock(NodeRpc.class);
    when(rpc.call(
            eq(targetNode),
            eq(RelayP2pSignalService.OFFER),
            any(RelayP2pSignalService.OfferRequest.class),
            any(Duration.class)))
        .thenReturn(new RelayP2pSignalService.Ack(false, "UNAUTHORIZED"));
    var service =
        new RelayP2pSignalService(
            localNode,
            rpc,
            routes,
            mock(RelayTarget.class),
            mock(EnvironmentRepository.class),
            mock(RelayConnections.class),
            mock(SystemSettingsSnapshot.class),
            mock(ScheduledExecutorService.class));
    Long user = nextId();
    var failure = new CompletableFuture<P2pSignal>();

    service.offerBrowser(
        new BrowserSource(user, UUID.randomUUID()),
        signalId,
        environment,
        instance,
        RelayTypes.encodePublicKey(new byte[32]),
        "offer-sdp",
        failure::complete);

    assertEquals("UNAUTHORIZED", failure.get(5, TimeUnit.SECONDS).getFailure());
  }

  @Test
  void doesNotForwardWhenTargetAuthorizationRejectsTheOffer() throws Exception {
    UUID localNode = UUID.randomUUID();
    Long environment = nextId();
    UUID instance = UUID.randomUUID();
    UUID signalId = UUID.randomUUID();
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var target = mock(RelayTarget.class);
    when(target.authorizeRelay(any()))
        .thenReturn(
            new RelayTarget.RelayAuthorization(
                null, null, RelayTarget.AdmissionFailure.UNAUTHORIZED));
    var connections = mock(RelayConnections.class);
    var settings = mock(SystemSettingsSnapshot.class);
    var service =
        new RelayP2pSignalService(
            localNode,
            mock(NodeRpc.class),
            routes,
            target,
            environments(),
            connections,
            settings,
            mock(ScheduledExecutorService.class));
    var failure = new CompletableFuture<P2pSignal>();

    service.offerBrowser(
        new BrowserSource(nextId(), UUID.randomUUID()),
        signalId,
        environment,
        instance,
        RelayTypes.encodePublicKey(new byte[32]),
        "offer-sdp",
        failure::complete);

    P2pSignal denied = failure.get(5, TimeUnit.SECONDS);
    assertTrue(denied.hasFailure());
    assertEquals("UNAUTHORIZED", denied.getFailure());
    verifyNoInteractions(connections);
  }

  @Test
  void doesNotSignalThroughRelayOnlyTargetToNonOwner() throws Exception {
    UUID localNode = UUID.randomUUID();
    Long environment = nextId();
    UUID instance = UUID.randomUUID();
    Long actor = nextId();
    UUID signalId = UUID.randomUUID();
    Daemon daemon =
        new Daemon(
            environment, instance, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var target = mock(RelayTarget.class);
    when(target.authorizeRelay(any()))
        .thenReturn(new RelayTarget.RelayAuthorization(daemon, actor, null));
    Environment relayOnly = new Environment();
    relayOnly.setId(environment);
    relayOnly.setOwnerUserId(nextId());
    relayOnly.setRelayOnly(true);
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    when(environments.getById(environment)).thenReturn(relayOnly);
    var connections = mock(RelayConnections.class);
    var service =
        new RelayP2pSignalService(
            localNode,
            mock(NodeRpc.class),
            routes,
            target,
            environments,
            connections,
            mock(SystemSettingsSnapshot.class),
            mock(ScheduledExecutorService.class));
    var failure = new CompletableFuture<P2pSignal>();

    service.offerBrowser(
        new BrowserSource(actor, UUID.randomUUID()),
        signalId,
        environment,
        instance,
        RelayTypes.encodePublicKey(new byte[32]),
        "offer-sdp",
        failure::complete);

    assertEquals("UNAUTHORIZED", failure.get(5, TimeUnit.SECONDS).getFailure());
    verifyNoInteractions(connections);
  }

  @Test
  void acceptsFailureUpTo256Utf8BytesAndRejectsLongerFailureOnAnswer() throws Exception {
    UUID localNode = UUID.randomUUID();
    Long environment = nextId();
    UUID instance = UUID.randomUUID();
    Long user = nextId();
    UUID signalId = UUID.randomUUID();
    Daemon daemon =
        new Daemon(
            environment, instance, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(localNode)));
    var target = mock(RelayTarget.class);
    when(target.authorizeRelay(any()))
        .thenReturn(new RelayTarget.RelayAuthorization(daemon, user, null));
    var connections = mock(RelayConnections.class);
    when(connections.signal(eq(daemon), any(P2pSignal.class))).thenReturn(true);
    when(connections.isReady(daemon)).thenReturn(true);
    var settings = mock(SystemSettingsSnapshot.class);
    var system = mock(SystemSettings.class);
    when(settings.get()).thenReturn(system);
    when(system.mux()).thenReturn(new SystemSettings.Mux(List.of(), 0));
    var forwarded = new CompletableFuture<P2pSignal>();
    doAnswer(
            invocation -> {
              forwarded.complete(invocation.getArgument(1));
              return true;
            })
        .when(connections)
        .signal(eq(daemon), any(P2pSignal.class));
    var reply = new CompletableFuture<P2pSignal>();
    var service =
        new RelayP2pSignalService(
            localNode,
            mock(NodeRpc.class),
            routes,
            target,
            environments(),
            connections,
            settings,
            mock(ScheduledExecutorService.class));

    service.offerBrowser(
        new BrowserSource(user, UUID.randomUUID()),
        signalId,
        environment,
        instance,
        RelayTypes.encodePublicKey(new byte[32]),
        "offer-sdp",
        reply::complete);
    forwarded.get(5, TimeUnit.SECONDS);

    String maxFailure = "界".repeat(85) + "a";
    service.offerDaemon(
        daemon,
        P2pSignal.newBuilder().setSignalId(signalId.toString()).setFailure(maxFailure).build());
    assertEquals(maxFailure, reply.get(5, TimeUnit.SECONDS).getFailure());

    // 超过 256 UTF-8 字节的远端失败回执被 ANSWER RPC 拒绝。
    var rpc = mock(NodeRpc.class);
    var answerHandler =
        new CompletableFuture<
            NodeRpc.Handler<RelayP2pSignalService.AnswerRequest, RelayP2pSignalService.Ack>>();
    doAnswer(
            invocation -> {
              if (RelayP2pSignalService.ANSWER.equals(invocation.getArgument(0))) {
                answerHandler.complete(invocation.getArgument(1));
              }
              return null;
            })
        .when(rpc)
        .register(any(), any());
    var rpcService =
        new RelayP2pSignalService(
            localNode,
            rpc,
            routes,
            target,
            environments(),
            connections,
            settings,
            mock(ScheduledExecutorService.class));
    var handler = answerHandler.get(5, TimeUnit.SECONDS);
    var rpcId = UUID.randomUUID();
    var replies = new CopyOnWriteArrayList<P2pSignal>();
    var rpcForwarded = new CompletableFuture<P2pSignal>();
    doAnswer(
            invocation -> {
              rpcForwarded.complete(invocation.getArgument(1));
              return true;
            })
        .when(connections)
        .signal(eq(daemon), any(P2pSignal.class));
    rpcService.offerBrowser(
        new BrowserSource(user, UUID.randomUUID()),
        rpcId,
        environment,
        instance,
        RelayTypes.encodePublicKey(new byte[32]),
        "offer-sdp",
        replies::add);
    assertEquals(rpcId.toString(), rpcForwarded.get(5, TimeUnit.SECONDS).getSignalId());
    var tooLong =
        new RelayP2pSignalService.AnswerRequest(
            rpcId.toString(), environment, instance, null, maxFailure + "b");
    var valid =
        new RelayP2pSignalService.AnswerRequest(
            rpcId.toString(), environment, instance, null, maxFailure);
    var denied = new RelayP2pSignalService.Ack(false, "UNAUTHORIZED");
    assertEquals(denied, handler.handle(localNode, tooLong));
    assertTrue(replies.isEmpty());
    assertEquals(new RelayP2pSignalService.Ack(true, null), handler.handle(localNode, valid));
    assertEquals(denied, handler.handle(localNode, valid));
    assertEquals(
        List.of(
            P2pSignal.newBuilder().setSignalId(rpcId.toString()).setFailure(maxFailure).build()),
        replies);
  }
}
