package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;

import java.util.ArrayList;
import java.util.List;

/** LocalTurn control/reply validation rejects missing routing and correlation fields. */
class ControlProtocolLocalTurnTest {
  private static Envelope control(LocalTurnControl control) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_CONTROL)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setLocalTurnControl(control)
        .build();
  }

  private static Envelope result(LocalTurnResult result) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_RESULT)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setLocalTurnResult(result)
        .build();
  }

  @Test
  void acceptsProbeAndResultWithCorrelationIds() {
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes("codex"))
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setRunId(111L)
                        .setRequestId("req-a")
                        .setState(LocalTurnState.LOCAL_TURN_RUNNING)
                        .setHistory(LocalTurnHistory.LOCAL_HISTORY_COMPLETE)
                        .build())));
  }

  @Test
  void capsProbeRuntimesAtTheReviewedCatalog() {
    List<String> all = new ArrayList<>(LocalRuntimeIds.ALL);
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addAllRuntimes(all))
                        .build())));
    all.add("claude");
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addAllRuntimes(all))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes(" "))
                        .build())));
  }

  @Test
  void allowsEmptyAttachEpochForDiscovery() {
    LocalLaunchAuthorization authorization =
        LocalLaunchAuthorization.newBuilder()
            .setControlId(9109L)
            .setExecutionId(9110L)
            .setDaemonInstanceId("33333333-3333-4333-8333-333333333333")
            .setRouteGeneration("44444444-4444-4444-8444-444444444444")
            .setIssuedAtMillis(1)
            .build();
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRunId(111L)
                        .setRequestId("req-attach")
                        .setAttach(
                            LocalTurnAttach.newBuilder().setAuthorization(authorization).build())
                        .build())));
  }

  @Test
  void rejectsMissingActionOrRouteAndInvalidJson() {
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder().setRunId(111L).setRequestId("req-a").build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRunId(111L)
                        .setRequestId("req-a")
                        .setAnswer(
                            LocalTurnAnswer.newBuilder()
                                .setExecutionId(9110L)
                                .setQuestionId("question-a")
                                .setAnswerJson("not-json"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(LocalTurnResult.newBuilder().setRunId(111L).build())));
  }

  @Test
  void validatesStopJobByteLimit() {
    var builder =
        LocalTurnControl.newBuilder()
            .setRunId(9111L)
            .setRequestId("stop")
            .setStopJob(LocalTurnStopJob.newBuilder().setExecutionId(9112L).setJobId("job"));
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(control(builder.build())));
    builder.setStopJob(builder.getStopJob().toBuilder().setJobId(""));
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(control(builder.build())));
    builder.setStopJob(builder.getStopJob().toBuilder().setJobId("界".repeat(86)));
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(control(builder.build())));
  }
}
