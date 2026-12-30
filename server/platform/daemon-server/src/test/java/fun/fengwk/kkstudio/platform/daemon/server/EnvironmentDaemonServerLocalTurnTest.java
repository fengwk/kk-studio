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
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

class EnvironmentDaemonServerLocalTurnTest {
  private static final Long CONTROL_ID = 9007199254740994L;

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
            .setRunId(CONTROL_ID)
            .setRequestId("req-stale-route")
            .setStart(
                LocalTurnStart.newBuilder()
                    .setPlan(LocalTurnPlan.getDefaultInstance())
                    .setAuthorization(
                        LocalLaunchAuthorization.newBuilder()
                            .setControlId(9109L)
                            .setExecutionId(9110L)
                            .setDaemonInstanceId("33333333-3333-4333-8333-333333333333")
                            .setRouteGeneration("44444444-4444-4444-8444-444444444444")
                            .setIssuedAtMillis(1L)))
            .build();
    fixture.close(channel);
    channel = fixture.connectReady("c2");
    client = fixture.server.localTurn(ENVIRONMENT_ID.value()).orElseThrow();
    var startReply = client.exchange(originalAuthorization, Duration.ofSeconds(1));
    assertEquals(originalAuthorization, channel.lastEnvelope().getLocalTurnControl());
    fixture.receive(channel, localTurnResult(CONTROL_ID, "req-stale-route"));
    assertEquals(CONTROL_ID, startReply.get(1, TimeUnit.SECONDS).getRunId());

    try (AgentTurnSubscription subscription =
        client.subscribe(
            AgentTurnOpen.newBuilder()
                .setRunId(CONTROL_ID)
                .setExecutionId(9110L)
                .setStreamEpoch("epoch-local")
                .setCommittedCursor(0)
                .build())) {
      assertEquals(1, subscription.readEvent().getCursor());
    }

    LocalTurnControl control =
        LocalTurnControl.newBuilder()
            .setRequestId("req-local-1")
            .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes("codex"))
            .build();
    var response = client.exchange(control, Duration.ofSeconds(1));
    assertEquals(MessageType.LOCAL_TURN_CONTROL, channel.lastEnvelope().getMessageType());

    fixture.receive(channel, localTurnResult(CONTROL_ID + 1, "req-local-1"));
    assertFalse(response.isDone());
    fixture.receive(channel, localTurnResult(null, "req-local-1"));
    assertFalse(response.get(1, TimeUnit.SECONDS).hasRunId());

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
                    .setRunId(CONTROL_ID)
                    .setExecutionId(9110L)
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
                .setRequestId("req-timeout")
                .setProbe(LocalRuntimeProbe.getDefaultInstance())
                .build(),
            Duration.ofMillis(20));
    var failure = assertThrows(ExecutionException.class, () -> timeout.get(1, TimeUnit.SECONDS));
    assertTrue(failure.getCause() instanceof TimeoutException);
    awaitRemoval(fixture.server, "req-timeout");
    var sameRequestAfterTimeout =
        client.exchange(
            LocalTurnControl.newBuilder()
                .setRequestId("req-timeout")
                .setProbe(LocalRuntimeProbe.getDefaultInstance())
                .build(),
            Duration.ofSeconds(1));
    Envelope reply = localTurnResult(null, "req-timeout");
    fixture.receive(channel, reply);
    assertEquals(reply.getLocalTurnResult(), sameRequestAfterTimeout.get(1, TimeUnit.SECONDS));

    var disconnected =
        client.exchange(
            LocalTurnControl.newBuilder()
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
                    .setRequestId("req-disconnect")
                    .setProbe(LocalRuntimeProbe.getDefaultInstance())
                    .build(),
                Duration.ofSeconds(1));
    fixture.close(reconnected);
    assertTrue(sameRequestAfterDisconnect.isCompletedExceptionally());
  }

  // 原 future 完成时，whenComplete 的摘除动作可能仍在执行。
  private static void awaitRemoval(EnvironmentDaemonServer server, String requestId)
      throws ReflectiveOperationException {
    var coordinator = EnvironmentDaemonServer.class.getDeclaredField("localTurnCoordinator");
    coordinator.setAccessible(true);
    var target = coordinator.get(server);
    var lock = DaemonLocalTurnCoordinator.class.getDeclaredField("lock");
    var pending = DaemonLocalTurnCoordinator.class.getDeclaredField("pending");
    lock.setAccessible(true);
    pending.setAccessible(true);
    Object monitor = lock.get(target);
    Map<?, ?> requests = (Map<?, ?>) pending.get(target);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
    do {
      synchronized (monitor) {
        if (!requests.containsKey(requestId)) {
          return;
        }
      }
      Thread.onSpinWait();
    } while (System.nanoTime() < deadline);
    throw new AssertionError("timed out request still pending");
  }

  private static Envelope localTurnResult(Long runId, String requestId) {
    var result = LocalTurnResult.newBuilder().setRequestId(requestId);
    if (runId != null) {
      result.setRunId(runId);
    }
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_RESULT)
        .setEnvironmentId(ENVIRONMENT_ID.value())
        .setLocalTurnResult(result)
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
                    .setRequestId("req-lost-lease")
                    .setProbe(LocalRuntimeProbe.getDefaultInstance())
                    .build(),
                Duration.ofSeconds(1)));
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () ->
            client.subscribe(
                AgentTurnOpen.newBuilder()
                    .setRunId(CONTROL_ID)
                    .setExecutionId(9110L)
                    .setStreamEpoch("epoch-local")
                    .build()));
    fixture.close(channel);
  }
}
