package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;

import java.util.ArrayList;
import java.util.List;

/** Skills management rides the existing Local turn control channel with strict JSON payloads. */
class ControlProtocolLocalSkillsTest {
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
  void acceptsSkillsRequestAndResultJson() {
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(
                            LocalSkillsRequest.newBuilder().setRequestJson("{\"action\":\"list\"}"))
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(LocalSkillsResult.newBuilder().setResultJson("{\"items\":[]}"))
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(
                            LocalSkillsResult.newBuilder()
                                .setErrorCode("SOURCE_CHANGED")
                                .setErrorMessage("branch moved"))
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
                        .setTurnId("turn-a")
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
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addAllRuntimes(all))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes(" "))
                        .build())));
  }

  @Test
  void rejectsMalformedSkillsRequestAndResultShapes() {
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(LocalSkillsRequest.newBuilder().setRequestJson("[]"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(
                    LocalTurnControl.newBuilder()
                        .setRequestId("req-a")
                        .setSkills(
                            LocalSkillsRequest.newBuilder().setRequestJson("{\"action\":\"list\"}"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(
                            LocalSkillsResult.newBuilder()
                                .setResultJson("{\"items\":[]}")
                                .setErrorCode("SOURCE_CHANGED")
                                .setErrorMessage("branch moved"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(
                            LocalSkillsResult.newBuilder()
                                .setResultJson("{\"items\":[]}")
                                .setErrorMessage("branch moved"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(
                            LocalSkillsResult.newBuilder()
                                .setErrorCode("bad-code")
                                .setErrorMessage("branch moved"))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    LocalTurnResult.newBuilder()
                        .setTurnId("turn-a")
                        .setRequestId("req-a")
                        .setSkills(LocalSkillsResult.newBuilder().setResultJson("[]"))
                        .build())));
  }
}
