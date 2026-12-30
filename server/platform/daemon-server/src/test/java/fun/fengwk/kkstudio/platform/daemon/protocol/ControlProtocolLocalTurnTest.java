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
  void rejectsUnpairedSurrogatesInApproval() {
    var approval =
        LocalTurnApprove.newBuilder()
            .setExecutionId(9112L)
            .setApprovalId("😀")
            .setDecision(LocalTurnApprove.Decision.DENY)
            .setReason("😀")
            .build();
    var request = LocalTurnControl.newBuilder().setRunId(9111L).setRequestId("decision");
    assertDoesNotThrow(
        () -> ControlProtocolCodec.encodeBinary(control(request.setApprove(approval).build())));
    for (var invalid :
        List.of(
            approval.toBuilder().setApprovalId("\uD800"),
            approval.toBuilder().setReason("\uDC00"))) {
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.encodeBinary(control(request.setApprove(invalid).build())));
    }
  }

  @Test
  void validatesApprovalShapeAndUtf8Limits() {
    var approval =
        LocalTurnApprove.newBuilder()
            .setExecutionId(9112L)
            .setApprovalId("界".repeat(85) + "a")
            .setDecision(LocalTurnApprove.Decision.ALLOW)
            .build();
    var deny =
        approval.toBuilder()
            .setDecision(LocalTurnApprove.Decision.DENY)
            .setReason("界".repeat(1365) + "a")
            .build();
    var request = LocalTurnControl.newBuilder().setRunId(9111L).setRequestId("decision");
    for (var valid : List.of(approval, deny)) {
      assertDoesNotThrow(
          () -> ControlProtocolCodec.encodeBinary(control(request.setApprove(valid).build())));
    }
    for (var invalid :
        List.of(
            approval.toBuilder().clearApprovalId(),
            approval.toBuilder().setApprovalId(approval.getApprovalId() + "a"),
            approval.toBuilder().clearDecision(),
            approval.toBuilder().setDecisionValue(99),
            deny.toBuilder().setReason(deny.getReason() + "a"))) {
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.encodeBinary(control(request.setApprove(invalid).build())));
    }
  }

  @Test
  void permitsReceiptOnlyForAnswerAndSteerButNotApprovalOrProbe() {
    var request =
        LocalTurnControl.newBuilder().setRunId(9111L).setRequestId("request").setReceiptOnly(true);
    var answer =
        LocalTurnAnswer.newBuilder()
            .setExecutionId(9112L)
            .setQuestionId("question")
            .setAnswerJson("{\"kind\":\"declined\"}");
    assertDoesNotThrow(
        () -> ControlProtocolCodec.encodeBinary(control(request.setAnswer(answer).build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    request
                        .setSteer(
                            LocalTurnSteer.newBuilder().setExecutionId(9112L).setInput("more"))
                        .build())));
    var approve =
        LocalTurnApprove.newBuilder()
            .setExecutionId(9112L)
            .setApprovalId("approval")
            .setDecision(LocalTurnApprove.Decision.DENY);
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(control(request.setApprove(approve).build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    request
                        .clearRunId()
                        .setProbe(LocalRuntimeProbe.getDefaultInstance())
                        .build())));
  }

  @Test
  void validatesNoStartEvidenceWithoutRejectingLegitimateFailureResults() {
    var failure = LocalTurnResult.newBuilder().setRequestId("request").setErrorCode("UNAVAILABLE");
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(result(failure.build())));
    failure.setRunId(9111L);
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(result(failure.build())));
    var notStarted =
        failure.setExecutionId(9112L).setState(LocalTurnState.LOCAL_TURN_NOT_STARTED).build();
    for (var evidence :
        List.of(
            LocalNoStartEvidence.LOCAL_NO_START_SEALED,
            LocalNoStartEvidence.LOCAL_NO_START_DEFINITIVE_REJECTION)) {
      var proof = notStarted.toBuilder().setNoStartEvidence(evidence).build();
      assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(result(proof)));
      assertThrows(
          ControlProtocolException.class,
          () ->
              ControlProtocolCodec.encodeBinary(
                  result(proof.toBuilder().setStreamEpoch("epoch").build())));
    }
    var preProcessFailure =
        notStarted.toBuilder()
            .setNoStartEvidence(LocalNoStartEvidence.LOCAL_NO_START_PRE_PROCESS_FAILURE)
            .setStreamEpoch("epoch")
            .setAckedCursor(1)
            .setLastCursor(2)
            .setTerminal(LocalTurnTerminal.newBuilder().setEventJson("{\"type\":\"ended\"}"))
            .build();
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(result(preProcessFailure)));
    for (var invalid :
        List.of(
            notStarted.toBuilder().clearRunId().clearExecutionId(),
            notStarted.toBuilder().setNoStartEvidenceValue(99),
            preProcessFailure.toBuilder().clearTerminal(),
            preProcessFailure.toBuilder().setExit(LocalTurnExit.getDefaultInstance()),
            preProcessFailure.toBuilder().setState(LocalTurnState.LOCAL_TURN_RUNNING))) {
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.encodeBinary(result(invalid.build())));
    }
  }

  @Test
  void comparesCursorsAsUint64() {
    var snapshot =
        LocalTurnResult.newBuilder().setRunId(9111L).setRequestId("attach").setStreamEpoch("epoch");
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    snapshot
                        .setAckedCursor(Long.MAX_VALUE)
                        .setLastCursor(Long.MIN_VALUE)
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    snapshot
                        .setAckedCursor(Long.MIN_VALUE)
                        .setLastCursor(Long.MAX_VALUE)
                        .build())));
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
