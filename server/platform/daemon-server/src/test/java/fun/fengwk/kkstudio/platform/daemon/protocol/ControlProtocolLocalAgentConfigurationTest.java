package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

/** Capability-owned bytes are versioned without interpretation by foundation settings. */
class ControlProtocolLocalAgentConfigurationTest {

  private static Envelope config(int version, ByteString payload) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.CAPABILITY_CONFIG)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setCapabilityConfig(
            CapabilityConfig.newBuilder()
                .setCapability("local-agent")
                .setVersion(version)
                .setPayload(payload))
        .build();
  }

  @Test
  void acceptsOpaqueCapabilityPayloads() {
    ByteString payload =
        ByteString.copyFrom(
            LocalAgentConfiguration.newBuilder()
                .setMaxConcurrentSessions(128)
                .build()
                .toByteArray());
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(config(0, payload)));
  }

  @Test
  void rejectsNegativeVersion() {
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(config(-1, ByteString.EMPTY)));
  }
}
