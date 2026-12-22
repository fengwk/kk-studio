package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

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
                        .setRunId("turn-a")
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes("codex"))
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setRunId("turn-a")
                        .setRequestId("req-a")
                        .setState(LocalTurnState.LOCAL_TURN_RUNNING)
                        .setHistory(LocalTurnHistory.LOCAL_HISTORY_COMPLETE)
                        .build())));
  }

  @Test
  void allowsEmptyAttachEpochForDiscovery() {
    LocalLaunchAuthorization authorization =
        LocalLaunchAuthorization.newBuilder()
            .setExecutionId("exec-a")
            .setDaemonInstanceId("daemon-a")
            .setRouteGeneration("route-a")
            .setIssuedAtMillis(1)
            .build();
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRunId("turn-a")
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
                    LocalTurnControl.newBuilder()
                        .setRunId("turn-a")
                        .setRequestId("req-a")
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRunId("turn-a")
                        .setRequestId("req-a")
                        .setAnswer(
                            LocalTurnAnswer.newBuilder()
                                .setExecutionId("exec-a")
                                .setQuestionId("question-a")
                                .setAnswerJson("not-json"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(LocalTurnResult.newBuilder().setRunId("turn-a").build())));
  }

  @Test
  void validatesStopJobByteLimit() {
    var builder =
        LocalTurnControl.newBuilder()
            .setRunId("run")
            .setRequestId("stop")
            .setStopJob(LocalTurnStopJob.newBuilder().setExecutionId("execution").setJobId("job"));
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
