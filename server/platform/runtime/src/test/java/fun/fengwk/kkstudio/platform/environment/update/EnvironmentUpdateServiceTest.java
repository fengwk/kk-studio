package fun.fengwk.kkstudio.platform.environment.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.DaemonArchitecture;
import fun.fengwk.kkstudio.platform.daemon.DaemonConfigurationError;
import fun.fengwk.kkstudio.platform.daemon.DaemonConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdatePhase;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateProgress;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateCommandStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEvent;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEventLevel;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEventType;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 意图：验证更新路径只依赖当前 runtimeStatus，不持久任务；发送窗口结束后释放准入，回执失败只产生有界事件，目标版本 READY 才是最终事实。 */
class EnvironmentUpdateServiceTest {

  private static final EnvironmentId ENV = EnvironmentId.parse("1");

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
  private static final String CURRENT = "1.0.0";
  private static final UUID LEASE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final String TARGET = "1.0.1";

  private EnvironmentDaemonServer server;
  private EnvironmentRegistry registry;
  private EnvironmentRepository environmentRepository;
  private DaemonReleaseProvider releaseProvider;
  private EnvironmentUpdateService service;

  @BeforeEach
  void setUp() {
    server = mock(EnvironmentDaemonServer.class);
    registry = mock(EnvironmentRegistry.class);
    environmentRepository = mock(EnvironmentRepository.class);
    releaseProvider =
        (operatingSystem, architecture) -> Optional.of(new DaemonReleaseTarget(TARGET));
    service = newService();
    when(environmentRepository.getById(ENV.value())).thenReturn(new Environment());
    when(registry.find(ENV)).thenReturn(Optional.of(connection(CURRENT)));
    when(registry.ownerNodeId())
        .thenReturn(UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"));
    when(server.activeInvocationCount(ENV)).thenReturn(0);
    when(server.updateSnapshot(ENV, LEASE)).thenReturn(Optional.of(snapshot(CURRENT, null)));
  }

  private EnvironmentUpdateService newService() {
    return new EnvironmentUpdateService(
        server, registry, environmentRepository, releaseProvider, CLOCK);
  }

  @Test
  void runtimeStatusProjectsConfigurationErrorWithoutEchoingInput() {
    when(server.runtimeStatus(ENV))
        .thenReturn(
            Optional.of(
                snapshot(
                    CURRENT,
                    null,
                    new DaemonConfigurationStatus(
                        7L,
                        null,
                        new DaemonConfigurationError(8L, "INVALID_LSP_COMMAND", "lsp")))));

    EnvironmentRuntimeStatusDTO status = service.runtimeStatus(ENV);

    assertEquals(7L, status.getStatus().getConfiguration().getAppliedVersion());
    assertNull(status.getStatus().getConfiguration().getProxyUrl());
    assertEquals(8L, status.getStatus().getConfiguration().getError().getVersion());
    assertEquals("INVALID_LSP_COMMAND", status.getStatus().getConfiguration().getError().getCode());
    assertEquals("lsp", status.getStatus().getConfiguration().getError().getField());
  }

  @Test
  void sendsFixedTargetWithoutPersistingAndMarksDeliveryUnconfirmed() {
    EnvironmentUpdateStartDTO result = service.startUpdate(ENV);

    assertEquals(EnvironmentUpdateCommandStatus.SENT_UNCONFIRMED, result.getCommandStatus());
    assertEquals(CURRENT, result.getRuntimeStatus().getStatus().getDaemonVersion());
    ArgumentCaptor<DaemonUpdateCommand> command =
        ArgumentCaptor.forClass(DaemonUpdateCommand.class);
    InOrder order = inOrder(server);
    order.verify(server).beginUpdate(eq(ENV), eq(LEASE), any());
    order.verify(server).sendUpdate(eq(ENV), command.capture());
    order.verify(server).endUpdate(eq(ENV), any());
    assertEquals(TARGET, command.getValue().targetVersion());
    UUID.fromString(command.getValue().operationId());
  }

  @Test
  void replacementDuringReleaseProbeInvalidatesAllDecisions() {
    for (DaemonRuntimeSnapshot status :
        List.of(
            snapshot(TARGET, null),
            snapshot(CURRENT, new DaemonUpdateProgress(TARGET, 1, 2L)),
            snapshot(CURRENT, null))) {
      EnvironmentConnection old = connection(status.status().daemonVersion());
      when(registry.find(ENV)).thenReturn(Optional.of(old));
      when(server.updateSnapshot(ENV, LEASE)).thenReturn(Optional.of(status));
      releaseProvider =
          (os, arch) -> {
            EnvironmentConnection replacement =
                new EnvironmentConnection(
                    old.ownerNodeId(),
                    UUID.randomUUID(),
                    LiveEnvironmentStatus.READY,
                    connection(CURRENT).readyMetadata(),
                    List.of(),
                    NOW,
                    NOW.plusSeconds(600),
                    List.of());
            when(registry.find(ENV)).thenReturn(Optional.of(replacement));
            when(server.updateSnapshot(ENV, LEASE)).thenReturn(Optional.empty());
            when(server.updateSnapshot(ENV, replacement.leaseToken()))
                .thenReturn(Optional.of(snapshot(CURRENT, null)));
            return Optional.of(new DaemonReleaseTarget(TARGET));
          };
      assertThrows(DomainException.class, () -> newService().startUpdate(ENV));
      verify(server, never()).beginUpdate(any(), any(), any());
      verify(server, never()).sendUpdate(any(), any());
    }
  }

  @Test
  void currentTargetReturnsCurrentWithoutSending() {
    when(server.updateSnapshot(ENV, LEASE)).thenReturn(Optional.of(snapshot(TARGET, null)));

    EnvironmentUpdateStartDTO result = service.startUpdate(ENV);

    assertEquals(EnvironmentUpdateCommandStatus.CURRENT, result.getCommandStatus());
    assertEquals(TARGET, result.getRuntimeStatus().getStatus().getDaemonVersion());
    verify(server, never()).beginUpdate(any(), any(), any());
    verify(server, never()).sendUpdate(any(), any());
  }

  @Test
  void sameTargetProgressReturnsSnapshotWithoutStartingSecondCommand() {
    when(server.updateSnapshot(ENV, LEASE))
        .thenReturn(Optional.of(snapshot(CURRENT, new DaemonUpdateProgress(TARGET, 1, 2L))));

    EnvironmentUpdateStartDTO result = service.startUpdate(ENV);

    assertEquals(EnvironmentUpdateCommandStatus.IN_PROGRESS, result.getCommandStatus());
    assertEquals(TARGET, result.getRuntimeStatus().getStatus().getUpdate().getTargetVersion());
    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void differentTargetRejectsWithoutSending() {
    when(server.updateSnapshot(ENV, LEASE))
        .thenReturn(Optional.of(snapshot(CURRENT, new DaemonUpdateProgress("1.0.7", 1, 2L))));

    DomainException error = assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    assertTrue(error.getMessage().contains("1.0.7"), error.getMessage());
    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsWhenInvocationsAreInFlight() {
    when(server.activeInvocationCount(ENV)).thenReturn(2);

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsWhenDurableWorkRequiresEnvironment() {
    when(environmentRepository.hasActiveWork(ENV.value())).thenReturn(true);

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsWhenRuntimeSnapshotIsUnavailable() {
    when(server.updateSnapshot(ENV, LEASE)).thenReturn(Optional.empty());

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsWhenEnvironmentIsNotReady() {
    when(registry.find(ENV)).thenReturn(Optional.empty());

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsWhenOfficialReleaseIsUnavailable() {
    releaseProvider = (operatingSystem, architecture) -> Optional.empty();
    service = newService();

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsUnsupportedPlatform() {
    when(registry.find(ENV))
        .thenReturn(
            Optional.of(
                connection(
                    CURRENT, DaemonOperatingSystem.WINDOWS, DaemonArchitecture.ARM64.wireValue())));

    DomainException error = assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    assertTrue(error.getMessage().contains("windows-arm64"), error.getMessage());
    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void rejectsUnknownOrNonCanonicalArchitecture() {
    for (String reported : Arrays.asList(null, "x86_64", "AMD64")) {
      when(registry.find(ENV))
          .thenReturn(Optional.of(connection(CURRENT, DaemonOperatingSystem.LINUX, reported)));

      DomainException error = assertThrows(DomainException.class, () -> service.startUpdate(ENV));

      assertFalse(error.getMessage().contains("x86_64"), error.getMessage());
    }
    verify(server, never()).beginUpdate(any(), any(), any());
  }

  @Test
  void failedReceiptRecordsOneBoundedOperationalEventAndDoesNotAdvanceTaskState() {
    EnvironmentUpdateStartDTO started = service.startUpdate(ENV);
    assertEquals(EnvironmentUpdateCommandStatus.SENT_UNCONFIRMED, started.getCommandStatus());

    service.onUpdateResult(ENV, DaemonUpdatePhase.FAILED);

    ArgumentCaptor<EnvironmentEvent> event = ArgumentCaptor.forClass(EnvironmentEvent.class);
    verify(registry).recordEvent(eq(ENV), any(), event.capture());
    assertEquals(EnvironmentEventType.UPDATE_FAILED, event.getValue().type());
    assertEquals(EnvironmentEventLevel.WARN, event.getValue().level());
    assertEquals("daemon update failed", event.getValue().message());
    verify(server, times(1)).endUpdate(eq(ENV), any());
  }

  @Test
  void preparedReceiptIsBoundedAndCreatesNoEventOrTaskState() {
    service.startUpdate(ENV);

    service.onUpdateResult(ENV, DaemonUpdatePhase.PREPARED);

    verify(registry, never()).recordEvent(any(), any(), any());
  }

  @Test
  void beginRejectionDoesNotReleaseAnAdmissionOwnedByAnotherOperation() {
    doThrow(new EnvironmentCapabilityBusyException("another operation"))
        .when(server)
        .beginUpdate(eq(ENV), eq(LEASE), any());

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server, never()).sendUpdate(any(), any());
    verify(server, never()).endUpdate(any(), any());
  }

  @Test
  void sendBusyRecordsFailureAndAlwaysReleasesTransientAdmission() {
    doThrow(new EnvironmentCapabilityBusyException("outbound queue full"))
        .when(server)
        .sendUpdate(eq(ENV), any());

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server).beginUpdate(eq(ENV), eq(LEASE), any());
    verify(server).endUpdate(eq(ENV), any());
    verify(registry).recordEvent(eq(ENV), any(), any());
  }

  @Test
  void sendFailureReleasesTransientAdmissionAndRecordsFailure() {
    doThrow(new EnvironmentCapabilityUnavailableException("connection lost"))
        .when(server)
        .sendUpdate(eq(ENV), any());

    assertThrows(DomainException.class, () -> service.startUpdate(ENV));

    verify(server).beginUpdate(eq(ENV), eq(LEASE), any());
    verify(server).endUpdate(eq(ENV), any());
    verify(registry).recordEvent(eq(ENV), any(), any());
  }

  private static DaemonRuntimeSnapshot snapshot(String daemonVersion, DaemonUpdateProgress update) {
    return new DaemonRuntimeSnapshot(1L, new DaemonRuntimeStatus(daemonVersion, update));
  }

  private static DaemonRuntimeSnapshot snapshot(
      String daemonVersion, DaemonUpdateProgress update, DaemonConfigurationStatus configuration) {
    return new DaemonRuntimeSnapshot(
        1L, new DaemonRuntimeStatus(daemonVersion, update, configuration));
  }

  private static EnvironmentConnection connection(String daemonVersion) {
    return connection(
        daemonVersion, DaemonOperatingSystem.LINUX, DaemonArchitecture.AMD64.wireValue());
  }

  private static EnvironmentConnection connection(
      String daemonVersion, DaemonOperatingSystem operatingSystem, String architecture) {
    boolean windows = operatingSystem == DaemonOperatingSystem.WINDOWS;
    return new EnvironmentConnection(
        UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
        LEASE,
        LiveEnvironmentStatus.READY,
        new DaemonReadyMetadata(
            daemonVersion,
            new DaemonHostInfo(
                operatingSystem,
                "Asia/Shanghai",
                "dev",
                windows ? "C:\\Users\\dev" : "/home/dev",
                windows ? "C:\\Temp" : "/tmp/kk-studio",
                architecture)),
        List.of(),
        NOW,
        NOW.plusSeconds(600),
        List.of());
  }
}
