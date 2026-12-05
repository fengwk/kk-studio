package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Optional local-agent session limits are bounded before an environment config is sent. */
class ControlProtocolLocalAgentConfigurationTest {
  private static Envelope config(int maxConcurrentSessions) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ENVIRONMENT_CONFIG)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setEnvironmentConfig(
            EnvironmentConfig.newBuilder()
                .setVersion(1)
                .setConfig(
                    DaemonConfiguration.newBuilder()
                        .setStudioUrl("https://studio.example.test")
                        .setLocalAgent(
                            LocalAgentConfiguration.newBuilder()
                                .setMaxConcurrentSessions(maxConcurrentSessions)))
                .build())
        .build();
  }

  @Test
  void acceptsSupportedConcurrentSessionBounds() {
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(config(1)));
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(config(128)));
  }

  @Test
  void rejectsConcurrentSessionLimitsOutsideSupportedRange() {
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(config(0)));
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(config(129)));
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(config(-1)));
  }
}
