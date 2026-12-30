package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalNoStartEvidence;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnExit;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** {@link DaemonLocalTurnGateway} 将计划交由 Daemon 判定大小与接受性。 */
class DaemonLocalTurnGatewayTest {

  @Test
  void oversizedSerializedPlanIsSentToDaemonAndMapsItsInvalidPlanRejection() throws Exception {
    Long environmentId = 201L;
    UUID daemonInstanceId = UUID.randomUUID();
    UUID routeGeneration = UUID.randomUUID();
    Long runId = 202L;
    Long controlId = 203L;
    Long executionId = 204L;
    AtomicReference<LocalTurnControl> sent = new AtomicReference<>();

    EnvironmentLocalTurnClient client =
        new EnvironmentLocalTurnClient() {
          @Override
          public LocalTurnRouteIdentity routeIdentity() {
            return new LocalTurnRouteIdentity(
                environmentId, daemonInstanceId.toString(), routeGeneration);
          }

          @Override
          public CompletableFuture<LocalTurnResult> exchange(
              LocalTurnControl control, Duration timeout) {
            sent.set(control);
            // Mirrors Daemon rejectStart(..., "INVALID_PLAN") in environment/internal/localagent.
            return CompletableFuture.completedFuture(
                LocalTurnResult.newBuilder()
                    .setRunId(control.getRunId())
                    .setRequestId(control.getRequestId())
                    .setExecutionId(control.getStart().getAuthorization().getExecutionId())
                    .setState(LocalTurnState.LOCAL_TURN_NOT_STARTED)
                    .setErrorCode("INVALID_PLAN")
                    .setNoStartEvidence(LocalNoStartEvidence.LOCAL_NO_START_DEFINITIVE_REJECTION)
                    .build());
          }

          @Override
          public AgentTurnSubscription subscribe(AgentTurnOpen open) throws IOException {
            throw new UnsupportedOperationException();
          }
        };
    DaemonLocalTurnGateway gateway = new DaemonLocalTurnGateway(id -> Optional.of(client));

    // 序列化后的 LocalTurnPlan 超过 Daemon 的 256 KiB 计划上限。
    String inputText = "x".repeat(300 * 1024);
    LocalTurnPlan plan =
        new LocalTurnPlan(
            "claude", "model", "", "", List.of(), "/work", "", "", "", List.of(), false);
    LocalTurnGateway.PreparedPlan prepared =
        new LocalTurnGateway.PreparedPlan(
            plan, new LocalTurnGateway.Input(inputText, List.of()), null, List.of());
    LocalTurnGateway.Authorization authorization =
        new LocalTurnGateway.Authorization(
            executionId,
            controlId,
            daemonInstanceId,
            routeGeneration,
            System.currentTimeMillis(),
            false);

    LocalTurnGateway.Snapshot snapshot =
        gateway
            .connect(environmentId)
            .orElseThrow()
            .exchange(
                runId,
                "request-1",
                executionId,
                new LocalTurnGateway.Start(authorization, prepared, true));

    assertEquals(runId, sent.get().getRunId());
    assertEquals(controlId, sent.get().getStart().getAuthorization().getControlId());

    assertNotNull(sent.get(), "gateway must forward the plan instead of rejecting it locally");
    assertTrue(sent.get().hasStart());
    assertFalse(sent.get().getStart().getAuthorization().getEnvironmentOwner());
    assertTrue(sent.get().getStart().getPlan().getSerializedSize() > 256 * 1024);

    assertEquals(
        new LocalTurnGateway.Snapshot(
            LocalTurnGateway.State.NOT_STARTED,
            LocalTurnGateway.History.UNAVAILABLE,
            "",
            0,
            0,
            "INVALID_PLAN",
            "",
            "",
            null,
            false,
            LocalTurnGateway.NoStart.DEFINITIVE_REJECTION),
        snapshot);
  }

  @Test
  void exchangeSubscribeAndEventsUseRunIdWhileAuthorizationUsesControlId() throws Exception {
    Long environmentId = 201L;
    UUID daemonInstanceId = UUID.randomUUID();
    UUID routeGeneration = UUID.randomUUID();
    Long runId = 202L;
    Long controlId = 203L;
    Long executionId = 204L;
    AtomicReference<LocalTurnControl> sentControl = new AtomicReference<>();
    AtomicReference<AgentTurnOpen> sentOpen = new AtomicReference<>();
    AtomicReference<Long> eventRunId = new AtomicReference<>(runId);

    EnvironmentLocalTurnClient client =
        new EnvironmentLocalTurnClient() {
          @Override
          public LocalTurnRouteIdentity routeIdentity() {
            return new LocalTurnRouteIdentity(
                environmentId, daemonInstanceId.toString(), routeGeneration);
          }

          @Override
          public CompletableFuture<LocalTurnResult> exchange(
              LocalTurnControl control, Duration timeout) {
            sentControl.set(control);
            var reply =
                LocalTurnResult.newBuilder()
                    .setRunId(control.getRunId())
                    .setRequestId(control.getRequestId())
                    .setExecutionId(executionId)
                    .setState(LocalTurnState.LOCAL_TURN_RUNNING);
            if (control.hasAttach()) {
              reply
                  .setState(LocalTurnState.LOCAL_TURN_EXITED)
                  .setExit(LocalTurnExit.newBuilder().setConfirmed(true));
            }
            return CompletableFuture.completedFuture(reply.build());
          }

          @Override
          public AgentTurnSubscription subscribe(AgentTurnOpen open) {
            sentOpen.set(open);
            return new AgentTurnSubscription() {
              @Override
              public AgentTurnEvent readEvent() {
                return AgentTurnEvent.newBuilder()
                    .setRunId(eventRunId.get())
                    .setStreamEpoch(open.getStreamEpoch())
                    .setCursor(1)
                    .setRuntimeEventJson("{}")
                    .build();
              }

              @Override
              public void acknowledge(long committedCursor) {}

              @Override
              public void finish() {}

              @Override
              public void close() {}
            };
          }
        };
    DaemonLocalTurnGateway gateway = new DaemonLocalTurnGateway(id -> Optional.of(client));
    LocalTurnGateway.Connection connection = gateway.connect(environmentId).orElseThrow();
    LocalTurnGateway.Authorization authorization =
        new LocalTurnGateway.Authorization(
            executionId,
            controlId,
            daemonInstanceId,
            routeGeneration,
            System.currentTimeMillis(),
            true);
    LocalTurnPlan plan =
        new LocalTurnPlan(
            "claude", "model", "", "", List.of(), "/work", "", "", "", List.of(), false);
    LocalTurnGateway.PreparedPlan prepared =
        new LocalTurnGateway.PreparedPlan(
            plan, new LocalTurnGateway.Input("hi", List.of()), null, List.of());

    connection.exchange(
        runId, "req-1", executionId, new LocalTurnGateway.Start(authorization, prepared, true));

    assertTrue(sentControl.get().getStart().getPlan().getApprovals());
    assertTrue(sentControl.get().getStart().getAuthorization().getEnvironmentOwner());
    assertEquals(runId, sentControl.get().getRunId());
    assertNotEquals(controlId, sentControl.get().getRunId());
    assertEquals(controlId, authorization.controlId());
    var started = sentControl.get().getStart().getAuthorization();
    assertEquals(controlId, started.getControlId());
    var resumed =
        connection.exchange(
            runId,
            "req-2",
            executionId,
            new LocalTurnGateway.Attach(authorization, "epoch-1", 1, false));
    assertEquals(LocalTurnGateway.State.EXITED, resumed.state());
    assertTrue(resumed.exited());
    assertEquals(started, sentControl.get().getAttach().getAuthorization());

    try (LocalTurnGateway.Stream stream = connection.subscribe(runId, executionId, "epoch-1", 0)) {
      assertEquals(runId, sentOpen.get().getRunId());
      assertEquals(executionId, sentOpen.get().getExecutionId());
      LocalTurnGateway.Event event = stream.read();
      assertEquals(runId, event.runId());
      assertNotEquals(controlId, event.runId());
    }

    eventRunId.set(controlId);
    try (LocalTurnGateway.Stream stream = connection.subscribe(runId, executionId, "epoch-1", 1)) {
      assertThrows(IOException.class, stream::read);
    }
  }
}
