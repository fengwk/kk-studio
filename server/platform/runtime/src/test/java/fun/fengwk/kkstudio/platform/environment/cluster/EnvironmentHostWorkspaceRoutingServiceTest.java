package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

class EnvironmentHostWorkspaceRoutingServiceTest {

  private static final UUID OWNER = UUID.randomUUID();
  private static final HostStamp STAMP =
      new HostStamp(EnvironmentId.of(UUID.randomUUID()), UUID.randomUUID());
  private static final UUID SESSION = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
  private static final UUID THREAD = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final String COMMIT = "a".repeat(40);
  private static final HostWorkspace.Target TARGET =
      new HostWorkspace.Target(STAMP, SESSION, THREAD);

  private final EnvironmentHostRoutes routes = mock(EnvironmentHostRoutes.class);
  private final EnvironmentHostWorkspaceAdapter local = mock(EnvironmentHostWorkspaceAdapter.class);
  private final NodeRpc rpc = mock(NodeRpc.class);
  private final EnvironmentHostWorkspaceRoutingService service =
      new EnvironmentHostWorkspaceRoutingService(routes, local, rpc);

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void localOwnerUsesLocalAdapterAndRechecksFenceWithoutNodeRpc() {
    var checkout = new HostWorkspace.Checkout("/managed/dir", COMMIT);
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.local(OWNER));
    when(local.prepare(TARGET)).thenReturn(checkout);

    assertEquals(checkout, service.prepare(TARGET));
    verify(routes).requireLocal(STAMP);
    verify(local).prepare(TARGET);
    verifyNoInteractions(rpc);
  }

  @Test
  void remoteOwnerReceivesExactStampAndSessionFieldsAndLocalChecksAreNotRun() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    var remoteCheckout = new HostWorkspace.Checkout("/remote/dir", COMMIT);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_FORK),
            any(EnvironmentNodeRpc.WorkspaceForkRequest.class),
            eq(Duration.ofSeconds(28))))
        .thenReturn(remoteCheckout);

    assertEquals(remoteCheckout, service.fork(TARGET, COMMIT));

    ArgumentCaptor<EnvironmentNodeRpc.WorkspaceForkRequest> requestCaptor =
        ArgumentCaptor.forClass(EnvironmentNodeRpc.WorkspaceForkRequest.class);
    verify(rpc)
        .call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_FORK),
            requestCaptor.capture(),
            eq(Duration.ofSeconds(28)));
    EnvironmentNodeRpc.WorkspaceForkRequest sent = requestCaptor.getValue();
    assertEquals(STAMP.environmentId().value(), sent.environmentId());
    assertEquals(STAMP.daemonInstanceId(), sent.daemonInstanceId());
    assertEquals(SESSION, sent.sessionId());
    assertEquals(THREAD, sent.threadId());
    assertEquals(COMMIT, sent.commit());
    verify(routes).requireCurrent(STAMP);
    verify(routes, never()).requireLocal(STAMP);
    verify(local, never()).fork(any(), any());
  }

  @Test
  void remoteMergeBaseNullAndStableFailureCodesMapSymmetrically() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_MERGE_BASE),
            any(EnvironmentNodeRpc.WorkspaceMergeBaseRequest.class),
            eq(Duration.ofSeconds(18))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceCommitResponse(null))
        .thenThrow(
            new NodeRpc.Failure(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, "raw git /secret"))
        .thenThrow(new NodeRpc.Failure(EnvironmentHostQueries.HOST_PREPARATION_STALE, "moved"))
        .thenThrow(new IOException("connection reset"));

    assertNull(service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));

    DomainException missing =
        assertThrows(
            DomainException.class, () -> service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));
    assertEquals(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, missing.reason());
    assertFalse(missing.getMessage().contains("/secret"));

    DomainException stale =
        assertThrows(
            DomainException.class, () -> service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, stale.reason());

    DomainException unavailable =
        assertThrows(
            DomainException.class, () -> service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE, unavailable.reason());
  }

  @Test
  void availableReturnsFalseWhenOwnerOrCapabilityIsUnavailable() {
    when(routes.route(STAMP))
        .thenThrow(EnvironmentHostQueries.unavailable("not ready"))
        .thenThrow(EnvironmentHostQueries.stale("replaced"));
    assertFalse(service.available(STAMP));
    assertFalse(service.available(STAMP));

    doReturn(ClusterOwnerRoute.local(OWNER)).when(routes).route(STAMP);
    when(local.available(STAMP)).thenReturn(false);
    assertFalse(service.available(STAMP));
  }

  @Test
  void rejectsTransactionScopeBeforeRoutingOrValidation() {
    TransactionSynchronizationManager.initSynchronization();
    assertThrows(IllegalStateException.class, () -> service.inspect(TARGET));
    verifyNoInteractions(routes, rpc, local);
  }
}
