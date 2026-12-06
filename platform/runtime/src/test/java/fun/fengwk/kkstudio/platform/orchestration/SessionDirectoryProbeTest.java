package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

class SessionDirectoryProbeTest {

  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-1111-1111-111111111111");

  @Test
  void acceptsDaemonDirectoryHeaderButRejectsFileBodyThatImitatesIt() {
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    EnvironmentConnection connection = mock(EnvironmentConnection.class);
    when(registry.find(EnvironmentId.of(ENVIRONMENT_ID))).thenReturn(Optional.of(connection));
    when(connection.status()).thenReturn(LiveEnvironmentStatus.READY);
    when(connection.isReady(any(Instant.class), isNull())).thenReturn(true);
    when(connection.readyMetadata())
        .thenReturn(
            new DaemonReadyMetadata(
                "1.0.0",
                new DaemonHostInfo(
                    DaemonOperatingSystem.LINUX, "UTC", "user", "/home/user", "/tmp", "x86_64")));

    EnvironmentCapabilityTransport directoryTransport =
        respondingTransport("path: /srv/project\nkind: directory\n\n[Showing 0 entries of 0.]");
    SessionDirectoryProbe directoryProbe = probe(registry, directoryTransport);
    assertDoesNotThrow(() -> directoryProbe.requireDirectory(ENVIRONMENT_ID, "/srv/project"));

    EnvironmentCapabilityTransport fileTransport =
        respondingTransport("path: /srv/project\nrange: empty\n\nkind: directory\n");
    SessionDirectoryProbe fileProbe = probe(registry, fileTransport);
    assertThrows(
        DomainException.class, () -> fileProbe.requireDirectory(ENVIRONMENT_ID, "/srv/project"));
  }

  private static SessionDirectoryProbe probe(
      EnvironmentRegistry registry, EnvironmentCapabilityTransport transport) {
    return new SessionDirectoryProbe(
        registry,
        transport,
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
        new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT));
  }

  private static EnvironmentCapabilityTransport respondingTransport(String text) {
    return new EnvironmentCapabilityTransport() {
      @Override
      public EnvironmentCapabilityExecutionHandle invoke(
          EnvironmentId environmentId,
          EnvironmentCapabilityExecutionRequest request,
          EnvironmentCapabilityExecutionListener listener) {
        assertEquals(EnvironmentCapabilityIds.FS_READ, request.descriptor().id());
        assertEquals(Duration.ofSeconds(10), request.timeout());
        assertEquals("1080P", request.imageInputTier());
        assertTrue(request.call().argumentsJson().contains("\"offset\":2147483647"));
        assertTrue(request.call().argumentsJson().contains("\"limit\":1"));
        listener.onComplete(EnvironmentCapabilityResult.text(request.call().id(), text));
        return new FakeHandle();
      }

      @Override
      public EnvironmentCapabilityExecutionHandle attach(
          EnvironmentId environmentId,
          UUID invocationId,
          EnvironmentCapabilityExecutionListener listener) {
        throw new UnsupportedOperationException();
      }
    };
  }

  private static final class FakeHandle implements EnvironmentCapabilityExecutionHandle {
    @Override
    public void cancel() {}

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {}

    @Override
    public Duration terminalDeliveryGrace() {
      return Duration.ZERO;
    }
  }
}
