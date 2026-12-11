package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

class ControlProtocolCapabilityConfigTest {

  private static final String ENVIRONMENT_ID = ControlProtocolFixtures.ENVIRONMENT_ID;

  @Test
  void validatesConfigAndResultPayloads() {
    Envelope config =
        Envelope.newBuilder()
            .setMessageType(MessageType.CAPABILITY_CONFIG)
            .setEnvironmentId(ENVIRONMENT_ID)
            .setCapabilityConfig(
                CapabilityConfig.newBuilder()
                    .setCapability("file")
                    .setVersion(7L)
                    .setPayload(ByteString.copyFromUtf8("opaque config")))
            .build();
    Envelope result =
        Envelope.newBuilder()
            .setMessageType(MessageType.CAPABILITY_CONFIG_RESULT)
            .setEnvironmentId(ENVIRONMENT_ID)
            .setCapabilityConfigResult(
                CapabilityConfigResult.newBuilder()
                    .setCapability("file")
                    .setVersion(7L)
                    .setCode("INVALID_CONFIG")
                    .setField("endpoint"))
            .build();

    assertDoesNotThrow(() -> ControlProtocolValidator.validate(config));
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(result));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                result.toBuilder()
                    .setCapabilityConfigResult(
                        result.getCapabilityConfigResult().toBuilder()
                            .setVersion(0L)
                            .clearCode()
                            .clearField())
                    .build()));
  }

  @Test
  void rejectsInvalidScopeCapabilityVersionAndResultShape() {
    Envelope validConfig =
        Envelope.newBuilder()
            .setMessageType(MessageType.CAPABILITY_CONFIG)
            .setEnvironmentId(ENVIRONMENT_ID)
            .setCapabilityConfig(CapabilityConfig.newBuilder().setCapability("file").setVersion(1L))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                validConfig.toBuilder().clearEnvironmentId().build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                validConfig.toBuilder()
                    .setCapabilityConfig(
                        validConfig.getCapabilityConfig().toBuilder().setVersion(-1L))
                    .build()));

    Envelope invalidResult =
        Envelope.newBuilder()
            .setMessageType(MessageType.CAPABILITY_CONFIG_RESULT)
            .setEnvironmentId(ENVIRONMENT_ID)
            .setCapabilityConfigResult(
                CapabilityConfigResult.newBuilder()
                    .setCapability("file")
                    .setVersion(1L)
                    .setField("endpoint"))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolValidator.validate(invalidResult));
  }
}
