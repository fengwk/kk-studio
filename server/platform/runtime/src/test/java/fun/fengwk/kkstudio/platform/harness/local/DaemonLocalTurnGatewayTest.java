package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalNoStartEvidence;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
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
    UUID environmentId = UUID.randomUUID();
    UUID daemonInstanceId = UUID.randomUUID();
    UUID routeGeneration = UUID.randomUUID();
    UUID turnId = UUID.randomUUID();
    UUID executionId = UUID.randomUUID();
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
            executionId, turnId, daemonInstanceId, routeGeneration, System.currentTimeMillis());

    LocalTurnGateway.Snapshot snapshot =
        gateway
            .connect(environmentId)
            .orElseThrow()
            .exchange(
                turnId,
                "request-1",
                executionId,
                new LocalTurnGateway.Start(authorization, prepared));

    assertNotNull(sent.get(), "gateway must forward the plan instead of rejecting it locally");
    assertTrue(sent.get().hasStart());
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
}
