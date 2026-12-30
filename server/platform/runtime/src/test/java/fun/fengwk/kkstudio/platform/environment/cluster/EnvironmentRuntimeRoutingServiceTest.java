package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

class EnvironmentRuntimeRoutingServiceTest {

  private static final EnvironmentId ENVIRONMENT = EnvironmentId.parse("1");

  private final EnvironmentUpdateService local = mock(EnvironmentUpdateService.class);
  private final EnvironmentOwnerRoutes routes = mock(EnvironmentOwnerRoutes.class);
  private final NodeRpc rpc = mock(NodeRpc.class);
  private final EnvironmentRuntimeRoutingService service =
      new EnvironmentRuntimeRoutingService(local, routes, rpc);

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void remoteRuntimeReadCallsExactOwnerAndDoesNotFallBackLocally() throws IOException {
    UUID peer = UUID.randomUUID();
    var route = ClusterOwnerRoute.remote(peer);
    var snapshot = new EnvironmentRuntimeStatusDTO();
    when(routes.runtimeRoute(ENVIRONMENT)).thenReturn(Optional.of(route));
    when(rpc.call(
            eq(peer),
            eq(EnvironmentNodeRpc.RUNTIME_STATUS),
            any(EnvironmentNodeRpc.EnvironmentRequest.class),
            eq(Duration.ofSeconds(5))))
        .thenReturn(snapshot);

    assertEquals(snapshot, service.runtimeStatus(ENVIRONMENT));

    verify(rpc)
        .call(
            peer,
            EnvironmentNodeRpc.RUNTIME_STATUS,
            new EnvironmentNodeRpc.EnvironmentRequest(ENVIRONMENT.value()),
            Duration.ofSeconds(5));
    verify(local, never()).runtimeStatus(any());
  }

  @Test
  void remoteUpdatePreservesOwnerBusinessFailureWithoutRetrying() throws IOException {
    UUID peer = UUID.randomUUID();
    var route = ClusterOwnerRoute.remote(peer);
    when(routes.route(ENVIRONMENT)).thenReturn(Optional.of(route));
    when(rpc.call(
            eq(peer),
            eq(EnvironmentNodeRpc.START_UPDATE),
            any(EnvironmentNodeRpc.EnvironmentRequest.class),
            eq(Duration.ofSeconds(15))))
        .thenThrow(new NodeRpc.Failure("in_use", "environment runtime operation is busy"));

    DomainException failure =
        assertThrows(DomainException.class, () -> service.startUpdate(ENVIRONMENT));

    assertEquals("in_use", failure.code().code());
    assertEquals("environment runtime operation is busy", failure.getMessage());
    verify(rpc)
        .call(
            peer,
            EnvironmentNodeRpc.START_UPDATE,
            new EnvironmentNodeRpc.EnvironmentRequest(ENVIRONMENT.value()),
            Duration.ofSeconds(15));
    verify(local, never()).startUpdate(any());
  }

  @Test
  void updateUnavailableBeforeAdmissionKeepsOrdinaryUnavailableDetail() throws IOException {
    UUID peer = UUID.randomUUID();
    when(routes.route(ENVIRONMENT)).thenReturn(Optional.of(ClusterOwnerRoute.remote(peer)));
    var unavailable = new NodeRpc.Unavailable(false, new IOException());
    when(rpc.call(eq(peer), eq(EnvironmentNodeRpc.START_UPDATE), any(), any()))
        .thenThrow(unavailable);

    var error = assertThrows(DomainException.class, () -> service.startUpdate(ENVIRONMENT));
    assertEquals("unavailable", error.code().code());
    assertEquals("ENVIRONMENT_UNAVAILABLE", error.reason());
    assertEquals("environment owner is unavailable", error.getMessage());
    assertSame(unavailable, error.getCause());
    verify(rpc).call(eq(peer), eq(EnvironmentNodeRpc.START_UPDATE), any(), any());
    verify(local, never()).startUpdate(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {NodeRpc.INVALID_RESPONSE, NodeRpc.RESPONSE_TOO_LARGE})
  void updateWithoutDecodableReplyReportsUncertainOutcome(String code) throws IOException {
    UUID peer = UUID.randomUUID();
    when(routes.route(ENVIRONMENT)).thenReturn(Optional.of(ClusterOwnerRoute.remote(peer)));
    when(rpc.call(eq(peer), eq(EnvironmentNodeRpc.START_UPDATE), any(), any()))
        .thenThrow(new NodeRpc.Failure(code, "Unusable RPC response"));

    var error = assertThrows(DomainException.class, () -> service.startUpdate(ENVIRONMENT));
    assertEquals("unavailable", error.code().code());
    assertEquals("ENVIRONMENT_UNAVAILABLE", error.reason());
    assertEquals(
        "The update command may have been sent. Check the environment runtime status first.",
        error.getMessage());
    verify(rpc).call(eq(peer), eq(EnvironmentNodeRpc.START_UPDATE), any(), any());
    verify(local, never()).startUpdate(any());
  }

  @Test
  void remoteRuntimeCallRejectsActiveTransactionBeforeNetworking() throws IOException {
    UUID peer = UUID.randomUUID();
    when(routes.runtimeRoute(ENVIRONMENT)).thenReturn(Optional.of(ClusterOwnerRoute.remote(peer)));
    TransactionSynchronizationManager.initSynchronization();

    assertThrows(IllegalStateException.class, () -> service.runtimeStatus(ENVIRONMENT));

    verify(rpc, never()).call(any(), any(), any(), any());
  }

  @Test
  void ownerRouteAbsenceFailsClosed() throws IOException {
    when(routes.runtimeRoute(ENVIRONMENT)).thenReturn(Optional.empty());

    DomainException failure =
        assertThrows(DomainException.class, () -> service.runtimeStatus(ENVIRONMENT));

    assertEquals("ENVIRONMENT_UNAVAILABLE", failure.reason());
    verify(rpc, never()).call(any(), any(), any(), any());
  }
}
