package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeProbe;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnStart;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

class EnvironmentDaemonServerLocalTurnTest {
  private static final String TURN_ID = "turn-local";

  @Test
  void localTurnExchangeForwardsOriginalAuthorizationAndFencesCurrentRoute() throws Exception {
    EnvironmentDaemonServerTestSupport.Fixture fixture =
        new EnvironmentDaemonServerTestSupport.Fixture();
    EnvironmentDaemonServerTestSupport.FakeControlChannel channel = fixture.connectReady("c1");

    var client = fixture.server.localTurn(ENVIRONMENT_ID.value()).orElseThrow();
    LocalTurnRouteIdentity route = client.routeIdentity();
    assertEquals(ENVIRONMENT_ID.value(), route.environmentId());
    assertEquals(EnvironmentDaemonServerTestSupport.INSTANCE_ID, route.daemonInstanceId());
    assertEquals(EnvironmentDaemonServerTestSupport.ROUTE_GENERATION, route.routeGeneration());

    LocalTurnControl originalAuthorization =
        LocalTurnControl.newBuilder()
            .setRunId(TURN_ID)
            .setRequestId("req-stale-route")
            .setStart(
                LocalTurnStart.newBuilder()
                    .setPlan(LocalTurnPlan.getDefaultInstance())
                    .setAuthorization(
                        LocalLaunchAuthorization.newBuilder()
                            .setTurnId("66666666-6666-4666-8666-666666666666")
                            .setExecutionId("55555555-5555-4555-8555-555555555555")
                            .setDaemonInstanceId("33333333-3333-4333-8333-333333333333")
                            .setRouteGeneration("44444444-4444-4444-8444-444444444444")
                            .setIssuedAtMillis(1L)))
            .build();
    fixture.close(channel);
    channel = fixture.connectReady("c2");
    client = fixture.server.localTurn(ENVIRONMENT_ID.value()).orElseThrow();
    var startReply = client.exchange(originalAuthorization, Duration.ofSeconds(1));
    assertEquals(originalAuthorization, channel.lastEnvelope().getLocalTurnControl());
    fixture.receive(channel, localTurnResult(TURN_ID, "req-stale-route"));
    assertEquals(TURN_ID, startReply.get(1, TimeUnit.SECONDS).getRunId());

    try (AgentTurnSubscription subscription =
        client.subscribe(
            AgentTurnOpen.newBuilder()
                .setRunId(TURN_ID)
                .setExecutionId("55555555-5555-4555-8555-555555555555")
                .setStreamEpoch("epoch-local")
                .setCommittedCursor(0)
                .build())) {
      assertEquals(1, subscription.readEvent().getCursor());
      subscription.acknowledge(1);
      assertEquals(1, cursor(subscription, "acknowledgedCursor"));
    }

    LocalTurnControl control =
        LocalTurnControl.newBuilder()
            .setRunId(TURN_ID)
            .setRequestId("req-local-1")
            .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes("codex"))
            .build();
    var response = client.exchange(control, Duration.ofSeconds(1));
    assertEquals(MessageType.LOCAL_TURN_CONTROL, channel.lastEnvelope().getMessageType());

    fixture.receive(channel, localTurnResult("wrong-turn", "req-local-1"));
    assertFalse(response.isDone());
    fixture.receive(channel, localTurnResult(TURN_ID, "req-local-1"));
    assertEquals(TURN_ID, response.get(1, TimeUnit.SECONDS).getRunId());

    var staleClient = client;
    fixture.close(channel);
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () ->
            staleClient.exchange(
                control.toBuilder().setRequestId("req-local-2").build(), Duration.ofSeconds(1)));
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () ->
            staleClient.subscribe(
                AgentTurnOpen.newBuilder()
                    .setRunId(TURN_ID)
                    .setExecutionId("55555555-5555-4555-8555-555555555555")
                    .setStreamEpoch("epoch-local")
                    .build()));
  }

  @Test
  void localTurnTimeoutAndDisconnectCleanPendingRequests() throws Exception {
    EnvironmentDaemonServerTestSupport.Fixture fixture =
        new EnvironmentDaemonServerTestSupport.Fixture();
    EnvironmentDaemonServerTestSupport.FakeControlChannel channel = fixture.connectReady("c1");
    var client = fixture.server.localTurn(ENVIRONMENT_ID.value()).orElseThrow();
    var timeout =
        client.exchange(
            LocalTurnControl.newBuilder()
                .setRunId(TURN_ID)
                .setRequestId("req-timeout")
                .setProbe(LocalRuntimeProbe.getDefaultInstance())
                .build(),
            Duration.ofMillis(20));
    assertThrows(CompletionException.class, timeout::join);
    var sameRequestAfterTimeout =
        client.exchange(
            LocalTurnControl.newBuilder()
                .setRunId(TURN_ID)
                .setRequestId("req-timeout")
                .setProbe(LocalRuntimeProbe.getDefaultInstance())
                .build(),
            Duration.ofMillis(20));
    assertThrows(CompletionException.class, sameRequestAfterTimeout::join);

    var disconnected =
        client.exchange(
            LocalTurnControl.newBuilder()
                .setRunId(TURN_ID)
                .setRequestId("req-disconnect")
                .setProbe(LocalRuntimeProbe.getDefaultInstance())
                .build(),
            Duration.ofSeconds(30));
    fixture.close(channel);
    assertTrue(disconnected.isCompletedExceptionally());
    EnvironmentDaemonServerTestSupport.FakeControlChannel reconnected = fixture.connectReady("c2");
    var sameRequestAfterDisconnect =
        fixture
            .server
            .localTurn(ENVIRONMENT_ID.value())
            .orElseThrow()
            .exchange(
                LocalTurnControl.newBuilder()
                    .setRunId(TURN_ID)
                    .setRequestId("req-disconnect")
                    .setProbe(LocalRuntimeProbe.getDefaultInstance())
                    .build(),
                Duration.ofSeconds(1));
    fixture.close(reconnected);
    assertTrue(sameRequestAfterDisconnect.isCompletedExceptionally());
  }

  private static Envelope localTurnResult(String turnId, String requestId) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_RESULT)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setLocalTurnResult(
            LocalTurnResult.newBuilder().setRunId(turnId).setRequestId(requestId).build())
        .build();
  }

  @Test
  void absentReadyRouteAndLostLeaseAreNotExposed() {
    EnvironmentDaemonServerTestSupport.Fixture fixture =
        new EnvironmentDaemonServerTestSupport.Fixture();
    assertTrue(fixture.server.localTurn(ENVIRONMENT_ID.value()).isEmpty());
    EnvironmentDaemonServerTestSupport.FakeControlChannel channel = fixture.connectReady("c1");
    fixture.leaseStore.holdsReadyLease = false;
    assertTrue(fixture.server.localTurn(ENVIRONMENT_ID.value()).isEmpty());
    fixture.leaseStore.holdsReadyLease = true;
    var client = fixture.server.localTurn(ENVIRONMENT_ID.value()).orElseThrow();
    fixture.leaseStore.holdsReadyLease = false;
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () ->
            client.exchange(
                LocalTurnControl.newBuilder()
                    .setRunId(TURN_ID)
                    .setRequestId("req-lost-lease")
                    .setProbe(LocalRuntimeProbe.getDefaultInstance())
                    .build(),
                Duration.ofSeconds(1)));
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () ->
            client.subscribe(
                AgentTurnOpen.newBuilder()
                    .setRunId(TURN_ID)
                    .setExecutionId("55555555-5555-4555-8555-555555555555")
                    .setStreamEpoch("epoch-local")
                    .build()));
    fixture.close(channel);
  }

  private static long cursor(Object subscription, String name) throws Exception {
    var field = subscription.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.getLong(subscription);
  }
}
