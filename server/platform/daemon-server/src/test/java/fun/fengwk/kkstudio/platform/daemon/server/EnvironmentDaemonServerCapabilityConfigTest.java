package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfigResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.FakeControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;

import java.util.Map;

class EnvironmentDaemonServerCapabilityConfigTest {

  @Test
  void sendsEnabledConfigAfterAppliedAndTracksApplyThenFailedAttemptSeparately() {
    Fixture fixture = new Fixture();
    ByteString payload = ByteString.copyFromUtf8("{\"enabled\":true}");
    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            0L,
            DaemonConfiguration.newBuilder().setBashExecutable("/bin/bash").build(),
            Map.of("file", payload)));

    FakeControlChannel channel = fixture.openSession("capability-config");
    assertEquals(0L, channel.countOf(MessageType.CAPABILITY_CONFIG));
    DaemonSession session = fixture.sessionOf(channel);
    session.receive(
        EnvironmentDaemonServerTestSupport.readyEnvelope(
            1L, new DaemonRuntimeStatus("1.0.9", null)));
    assertEquals(0L, channel.countOf(MessageType.CAPABILITY_CONFIG));
    assertTrue(session.applyCapabilities(channel, Fixture.enabledCapabilities()));

    Envelope initial =
        channel.envelopes().stream()
            .filter(envelope -> envelope.getMessageType() == MessageType.CAPABILITY_CONFIG)
            .findFirst()
            .orElseThrow();
    assertEquals("file", initial.getCapabilityConfig().getCapability());
    assertEquals(0L, initial.getCapabilityConfig().getVersion());
    assertEquals(payload, initial.getCapabilityConfig().getPayload());

    fixture.receive(channel, result("file", 0L, ""));
    DaemonCapabilityConfigurationStatus applied = capabilityStatus(fixture);
    assertEquals(0L, applied.appliedVersion());
    assertNull(applied.error());

    ByteString nextPayload = ByteString.copyFromUtf8("{\"enabled\":false}");
    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            1L,
            DaemonConfiguration.newBuilder().setBashExecutable("/bin/bash").build(),
            Map.of("file", nextPayload)));
    fixture.server.environmentChanged(ENVIRONMENT_ID);

    Envelope changed =
        channel.envelopes().stream()
            .filter(envelope -> envelope.getMessageType() == MessageType.CAPABILITY_CONFIG)
            .reduce((first, second) -> second)
            .orElseThrow();
    assertEquals(1L, changed.getCapabilityConfig().getVersion());
    assertEquals(nextPayload, changed.getCapabilityConfig().getPayload());

    fixture.receive(channel, result("file", 1L, "INVALID_CONFIG"));
    DaemonCapabilityConfigurationStatus failed = capabilityStatus(fixture);
    assertEquals(
        0L, failed.appliedVersion(), "failure must preserve the previous applied revision");
    assertEquals(1L, failed.error().version());
    assertEquals("INVALID_CONFIG", failed.error().code());
    assertEquals(failed, fixture.leaseStore.persistedCapabilityStatuses.getFirst());
  }

  @Test
  void keepsEarlierSuccessWhenNewerAttemptFails() {
    Fixture fixture = new Fixture();
    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            1L,
            DaemonConfiguration.getDefaultInstance(),
            Map.of("file", ByteString.copyFromUtf8("v1"))));
    FakeControlChannel channel = fixture.connectReady("capability-config-overlapping-attempts");

    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            2L,
            DaemonConfiguration.getDefaultInstance(),
            Map.of("file", ByteString.copyFromUtf8("v2"))));
    fixture.server.environmentChanged(ENVIRONMENT_ID);

    fixture.receive(channel, result("file", 1L, ""));
    DaemonCapabilityConfigurationStatus earlierSuccess = capabilityStatus(fixture);
    assertEquals(1L, earlierSuccess.appliedVersion());
    assertNull(earlierSuccess.error());

    fixture.receive(channel, result("file", 2L, "INVALID_CONFIG"));
    DaemonCapabilityConfigurationStatus newerFailure = capabilityStatus(fixture);
    assertEquals(1L, newerFailure.appliedVersion());
    assertEquals(2L, newerFailure.error().version());
    assertEquals("INVALID_CONFIG", newerFailure.error().code());
  }

  @Test
  void ignoresResultFromSupersededCapabilityConfigAttempt() {
    Fixture fixture = new Fixture();
    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            2L,
            DaemonConfiguration.newBuilder().setBashExecutable("/bin/bash").build(),
            Map.of("file", ByteString.copyFromUtf8("v2"))));
    FakeControlChannel channel = fixture.connectReady("capability-config-stale");

    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            3L,
            DaemonConfiguration.newBuilder().setBashExecutable("/bin/bash").build(),
            Map.of("file", ByteString.copyFromUtf8("v3"))));
    fixture.server.environmentChanged(ENVIRONMENT_ID);
    fixture.receive(channel, result("file", 2L, "INVALID_CONFIG"));

    DaemonCapabilityConfigurationStatus status = capabilityStatus(fixture);
    assertNull(status.appliedVersion());
    assertNull(status.error());
  }

  @Test
  void capabilityStatusDoesNotLeakAcrossConnections() {
    Fixture fixture = new Fixture();
    fixture.configs.put(
        ENVIRONMENT_ID,
        new EnvironmentConfigSnapshot(
            0L,
            DaemonConfiguration.getDefaultInstance(),
            Map.of("file", ByteString.copyFromUtf8("v0"))));
    FakeControlChannel first = fixture.connectReady("capability-config-reconnect");
    fixture.receive(first, result("file", 0L, ""));
    assertEquals(0L, capabilityStatus(fixture).appliedVersion());

    FakeControlChannel second = fixture.connectReady("capability-config-reconnect");
    assertNull(capabilityStatus(fixture).appliedVersion());
    assertNull(capabilityStatus(fixture).error());
    assertEquals(1L, second.countOf(MessageType.CAPABILITY_CONFIG));
  }

  private static Envelope result(String capability, long version, String code) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.CAPABILITY_CONFIG_RESULT)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setCapabilityConfigResult(
            CapabilityConfigResult.newBuilder()
                .setCapability(capability)
                .setVersion(version)
                .setCode(code))
        .build();
  }

  private static DaemonCapabilityConfigurationStatus capabilityStatus(Fixture fixture) {
    return fixture
        .server
        .runtimeStatus(ENVIRONMENT_ID)
        .orElseThrow()
        .status()
        .capabilityConfigurations()
        .getFirst();
  }
}
