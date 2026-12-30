package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

/** Protocol validator cases for peer signaling and plugin transfer calls. */
class ControlProtocolValidatorP2pTransferTest {

  private static final String SIGNAL_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";
  private static final String OPERATION_ID = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";

  private static Envelope p2p(P2pSignal signal) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.P2P_SIGNAL)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setP2PSignal(signal)
        .build();
  }

  private static Envelope executionCall(ExecutionCall call) {
    return ControlProtocolFixtures.executionCallEnvelope().toBuilder()
        .setExecutionCall(call)
        .build();
  }

  private static Envelope localTurnControl(LocalTurnControl control) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_CONTROL)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setLocalTurnControl(control)
        .build();
  }

  private static Envelope localTurnResult(LocalTurnResult result) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_RESULT)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setLocalTurnResult(result)
        .build();
  }

  private static void assertRejected(String message, Envelope envelope) {
    ControlProtocolException error =
        assertThrows(
            ControlProtocolException.class, () -> ControlProtocolValidator.validate(envelope));
    assertEquals(message, error.getMessage());
  }

  @Test
  void validatesP2pOfferDirectionsAndNetwork() {
    P2pSignal localOffer =
        P2pSignal.newBuilder()
            .setSignalId(SIGNAL_ID)
            .setOffer("offer-sdp")
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setDaemonInstanceId(ControlProtocolFixtures.DAEMON_INSTANCE_ID)
            .build();
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(p2p(localOffer)));

    P2pSignal forwardedOffer =
        P2pSignal.newBuilder()
            .setSignalId(SIGNAL_ID)
            .setOffer("offer-sdp")
            .setPeerKey(ByteString.copyFrom(new byte[32]))
            .setNetwork(
                P2pNetwork.newBuilder().setDaemonUdpPort(3478).addStunUrls("stun:stun.example.org"))
            .build();
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(p2p(forwardedOffer)));

    assertRejected(
        "Invalid P2P offer direction",
        p2p(localOffer.toBuilder().setPeerKey(ByteString.copyFrom(new byte[32])).build()));
    assertRejected(
        "Invalid forwarded P2P offer",
        p2p(P2pSignal.newBuilder().setSignalId(SIGNAL_ID).setOffer("offer-sdp").build()));
    assertRejected(
        "Invalid P2P network settings",
        p2p(
            forwardedOffer.toBuilder()
                .setNetwork(P2pNetwork.newBuilder().setDaemonUdpPort(65536))
                .build()));
    assertRejected(
        "p2pSignal.network.stunUrl must not be blank",
        p2p(
            forwardedOffer.toBuilder()
                .setNetwork(P2pNetwork.newBuilder().addStunUrls(""))
                .build()));
    assertRejected(
        "P2P signal description is required",
        p2p(P2pSignal.newBuilder().setSignalId(SIGNAL_ID).build()));
  }

  @Test
  void validatesP2pReplyFieldsAndSdpByteLimit() {
    P2pSignal reply = P2pSignal.newBuilder().setSignalId(SIGNAL_ID).setAnswer("answer-sdp").build();
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(p2p(reply)));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                p2p(
                    P2pSignal.newBuilder()
                        .setSignalId(SIGNAL_ID)
                        .setFailure("UNAUTHORIZED")
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                p2p(
                    P2pSignal.newBuilder()
                        .setSignalId(SIGNAL_ID)
                        .setFailure("a".repeat(256))
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                p2p(
                    P2pSignal.newBuilder()
                        .setSignalId(SIGNAL_ID)
                        .setFailure("界".repeat(85) + "a")
                        .build())));
    assertRejected(
        "p2pSignal.failure must not be blank",
        p2p(P2pSignal.newBuilder().setSignalId(SIGNAL_ID).setFailure("   ").build()));
    assertRejected(
        "p2pSignal.failure exceeds 256 UTF-8 bytes",
        p2p(P2pSignal.newBuilder().setSignalId(SIGNAL_ID).setFailure("a".repeat(257)).build()));
    assertRejected(
        "p2pSignal.failure exceeds 256 UTF-8 bytes",
        p2p(P2pSignal.newBuilder().setSignalId(SIGNAL_ID).setFailure("界".repeat(86)).build()));
    assertRejected(
        "Unexpected routing fields on P2P reply",
        p2p(reply.toBuilder().setPeerKey(ByteString.copyFrom(new byte[32])).build()));
    assertRejected(
        "p2pSignal.offer exceeds its limit",
        p2p(
            P2pSignal.newBuilder()
                .setSignalId(SIGNAL_ID)
                .setOffer("é".repeat(8_193))
                .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
                .setDaemonInstanceId(ControlProtocolFixtures.DAEMON_INSTANCE_ID)
                .build()));
  }

  @Test
  void limitsStunUrlsTo512Utf8Bytes() {
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                p2p(
                    P2pSignal.newBuilder()
                        .setSignalId(SIGNAL_ID)
                        .setOffer("offer-sdp")
                        .setPeerKey(ByteString.copyFrom(new byte[32]))
                        .setNetwork(P2pNetwork.newBuilder().addStunUrls("a".repeat(512)))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                p2p(
                    P2pSignal.newBuilder()
                        .setSignalId(SIGNAL_ID)
                        .setOffer("offer-sdp")
                        .setPeerKey(ByteString.copyFrom(new byte[32]))
                        .setNetwork(P2pNetwork.newBuilder().addStunUrls("a".repeat(513)))
                        .build())));
  }

  @Test
  void validatesPluginTransferPhaseAndArguments() {
    ExecutionCall validReserve =
        ControlProtocolFixtures.executionCallEnvelope().getExecutionCall().toBuilder()
            .setOperation("mcp.call")
            .clearArgs()
            .addArgs("user:vendor.plugin")
            .addArgs("--tool")
            .addArgs("section.run")
            .addArgs("{}")
            .setPluginTransfer(
                PluginTransfer.newBuilder()
                    .setOperationId(OPERATION_ID)
                    .setPhase(PluginTransferPhase.PLUGIN_TRANSFER_RESERVE))
            .build();
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(executionCall(validReserve)));
    for (PluginTransferPhase phase :
        new PluginTransferPhase[] {
          PluginTransferPhase.PLUGIN_TRANSFER_INVOKE,
          PluginTransferPhase.PLUGIN_TRANSFER_ABORT,
          PluginTransferPhase.PLUGIN_TRANSFER_STATUS
        }) {
      ExecutionCall phaseCall =
          validReserve.toBuilder()
              .clearArgs()
              .addArgs("user:vendor.plugin")
              .addArgs("--tool")
              .addArgs("section.run")
              .setPluginTransfer(
                  PluginTransfer.newBuilder().setOperationId(OPERATION_ID).setPhase(phase))
              .build();
      assertDoesNotThrow(() -> ControlProtocolValidator.validate(executionCall(phaseCall)));
    }

    ExecutionCall invalidPair = validReserve.toBuilder().setOperation("env.list").build();
    assertRejected("executionCall.pluginTransfer is invalid", executionCall(invalidPair));

    ExecutionCall invalidPhase =
        validReserve.toBuilder()
            .setPluginTransfer(
                PluginTransfer.newBuilder()
                    .setOperationId(OPERATION_ID)
                    .setPhase(PluginTransferPhase.PLUGIN_TRANSFER_UNSPECIFIED))
            .build();
    assertRejected("executionCall.pluginTransfer is invalid", executionCall(invalidPhase));

    ExecutionCall malformedPluginName =
        validReserve.toBuilder().setArgs(0, ".missing-prefix").build();
    assertRejected("executionCall.pluginTransfer is invalid", executionCall(malformedPluginName));

    ExecutionCall malformedOperationId =
        validReserve.toBuilder()
            .setPluginTransfer(
                PluginTransfer.newBuilder()
                    .setOperationId("not-a-uuid")
                    .setPhase(PluginTransferPhase.PLUGIN_TRANSFER_RESERVE))
            .build();
    assertRejected(
        "executionCall.pluginTransfer.operationId must be a canonical lowercase UUID",
        executionCall(malformedOperationId));
  }

  @Test
  void acceptsValidSteerAndControlReceiptPayloads() {
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                localTurnControl(
                    LocalTurnControl.newBuilder()
                        .setRunId(111L)
                        .setRequestId("request-a")
                        .setSteer(
                            LocalTurnSteer.newBuilder().setExecutionId(9113L).setInput("continue"))
                        .build())));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                localTurnResult(
                    LocalTurnResult.newBuilder()
                        .setRunId(111L)
                        .setRequestId("request-a")
                        .setControlReceiptJson("{\"accepted\":true}")
                        .build())));
    assertRejected(
        "localTurnResult.controlReceiptJson must be a JSON object",
        localTurnResult(
            LocalTurnResult.newBuilder()
                .setRunId(111L)
                .setRequestId("request-a")
                .setControlReceiptJson("[]")
                .build()));
  }

  @Test
  void validatesExecutionCallArgumentLimitsAndPluginMultilineArguments() {
    ExecutionCall base = ControlProtocolFixtures.executionCallEnvelope().getExecutionCall();
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                executionCall(
                    base.toBuilder()
                        .clearArgs()
                        .setOperation("mcp.call")
                        .addArgs("user:vendor.plugin")
                        .addArgs("--tool")
                        .addArgs("section.run")
                        .addArgs("--text")
                        .addArgs("line one\nline two\tcontinued")
                        .build())));

    ExecutionCall excessiveArgs = base.toBuilder().clearArgs().setOperation("env.list").build();
    for (int index = 0; index < 257; index++) {
      excessiveArgs = excessiveArgs.toBuilder().addArgs("arg").build();
    }
    assertRejected("executionCall.args exceeds its limit", executionCall(excessiveArgs));

    assertRejected(
        "executionCall.args contains an invalid argument",
        executionCall(base.toBuilder().addArgs("invalid\u0000argument").build()));

    assertRejected(
        "executionResult.errorCode is invalid",
        ControlProtocolFixtures.envelope(
            MessageType.EXECUTION_RESULT,
            Envelope.newBuilder()
                .setExecutionResult(ExecutionResult.newBuilder().setErrorCodeValue(999))));
  }
}
