package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

class EnvironmentHostWorkspaceRoutingServiceTest {

  private static final UUID OWNER = TestIds.key(141);
  private static final HostStamp STAMP =
      new HostStamp(EnvironmentId.of(TestIds.id(12)), UUID.randomUUID());
  private static final Long SESSION = TestIds.id(142);
  private static final Long THREAD = TestIds.id(143);
  private static final UUID TICKET = UUID.fromString("77777777-6666-4555-8444-333333333333");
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
  void routesReadOnlyCaptureWithExactOperationAndHostFence() throws IOException {
    when(routes.route(STAMP))
        .thenReturn(ClusterOwnerRoute.local(OWNER), ClusterOwnerRoute.remote(OWNER));
    when(local.captureReadOnly(TARGET, TICKET)).thenReturn(COMMIT);
    assertEquals(COMMIT, service.captureReadOnly(TARGET, TICKET));
    verify(routes).requireLocal(STAMP);
    var request =
        new EnvironmentNodeRpc.WorkspaceSnapshotRequest(
            STAMP.environmentId().value(), STAMP.daemonInstanceId(), SESSION, THREAD, TICKET);
    when(rpc.call(
            OWNER, EnvironmentNodeRpc.WORKSPACE_CAPTURE_READ_ONLY, request, Duration.ofSeconds(28)))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceCommitResponse(COMMIT));
    assertEquals(COMMIT, service.captureReadOnly(TARGET, TICKET));
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).snapshot(any(), any());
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
  void remoteMergeBaseAcceptsOnlyExplicitNullAndFailureCodesMapSymmetrically() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    var nodes = JsonNodeFactory.instance;
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_MERGE_BASE),
            any(EnvironmentNodeRpc.WorkspaceMergeBaseRequest.class),
            eq(Duration.ofSeconds(18))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceMergeBaseResponse(nodes.nullNode()))
        .thenThrow(
            new NodeRpc.Failure(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, "raw git /secret"))
        .thenThrow(new NodeRpc.Failure(HostWorkspace.WORKSPACE_MATERIAL_UNAVAILABLE, "raw path"))
        .thenThrow(new NodeRpc.Failure(EnvironmentHostQueries.HOST_PREPARATION_STALE, "moved"))
        .thenThrow(new IOException("connection reset"));

    assertNull(service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));

    DomainException missing =
        assertThrows(
            DomainException.class, () -> service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));
    assertEquals(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, missing.reason());
    assertFalse(missing.getMessage().contains("/secret"));

    DomainException material =
        assertThrows(
            DomainException.class, () -> service.mergeBase(STAMP, SESSION, COMMIT, "b".repeat(40)));
    assertEquals(DomainErrorCode.NOT_FOUND, material.code());
    assertEquals(HostWorkspace.WORKSPACE_MATERIAL_UNAVAILABLE, material.reason());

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
  void remoteRpcResponsesAreShapeValidatedBeforeReturningToCaller() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    var mapper = JsonValues.strictBuilder(JsonMapper.builder()).build();
    var nodes = JsonNodeFactory.instance;

    // Missing field (Java null) and empty string merge-base responses are rejected, never null.
    for (EnvironmentNodeRpc.WorkspaceMergeBaseResponse invalid :
        List.of(
            new EnvironmentNodeRpc.WorkspaceMergeBaseResponse(null),
            new EnvironmentNodeRpc.WorkspaceMergeBaseResponse(nodes.textNode("")))) {
      when(rpc.call(
              eq(OWNER),
              eq(EnvironmentNodeRpc.WORKSPACE_MERGE_BASE),
              any(EnvironmentNodeRpc.WorkspaceMergeBaseRequest.class),
              eq(Duration.ofSeconds(18))))
          .thenReturn(invalid);
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(
                  DomainException.class, () -> service.mergeBase(STAMP, SESSION, COMMIT, COMMIT))
              .reason());
    }

    // Prove mapper JSON roundtrip keeps explicit null distinguishable from missing field.
    byte[] explicitNull =
        mapper.writeValueAsBytes(
            new EnvironmentNodeRpc.WorkspaceMergeBaseResponse(nodes.nullNode()));
    var decodedNull =
        mapper.readValue(explicitNull, EnvironmentNodeRpc.WorkspaceMergeBaseResponse.class);
    assertEquals(nodes.nullNode(), decodedNull.commit());
    var missingNode =
        mapper.readValue(
            "{\"other\":1}".getBytes(StandardCharsets.UTF_8),
            EnvironmentNodeRpc.WorkspaceMergeBaseResponse.class);
    assertNull(missingNode.commit());

    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_PREPARE),
            any(EnvironmentNodeRpc.WorkspaceTargetRequest.class),
            eq(Duration.ofSeconds(28))))
        .thenReturn(new HostWorkspace.Checkout("relative/path", COMMIT))
        .thenReturn(new HostWorkspace.Checkout("/abs/path", "short"));
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.prepare(TARGET)).reason());
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.prepare(TARGET)).reason());

    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_DIFF),
            any(EnvironmentNodeRpc.WorkspaceDiffRequest.class),
            eq(Duration.ofSeconds(18))))
        .thenReturn(
            new EnvironmentNodeRpc.WorkspaceChangesResponse(
                List.of(new HostWorkspace.Change("../x", "ADDED"))));
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.diff(STAMP, SESSION, COMMIT, COMMIT))
            .reason());

    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_READ),
            any(EnvironmentNodeRpc.WorkspaceReadRequest.class),
            eq(Duration.ofSeconds(18))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceReadResponse(new byte[] {1, 2, 3}));
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.read(STAMP, SESSION, COMMIT, "a", 2))
            .reason());
  }

  @Test
  void remoteZeroByteReadRoundTripsEmptyPayload() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_READ),
            any(EnvironmentNodeRpc.WorkspaceReadRequest.class),
            eq(Duration.ofSeconds(18))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceReadResponse(new byte[0]));
    assertArrayEquals(new byte[0], service.read(STAMP, SESSION, COMMIT, "empty.txt", 1024));
  }

  @Test
  void rebuildTicketFlowRoutesExactStampAndTicketAndValidatesRemoteResults() throws Exception {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));

    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_ARM_REBUILD),
            any(EnvironmentNodeRpc.WorkspaceTargetRequest.class),
            eq(Duration.ofSeconds(28))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceTicketResponse(TICKET))
        .thenReturn(null);
    assertEquals(TICKET, service.armRebuild(TARGET));
    ArgumentCaptor<EnvironmentNodeRpc.WorkspaceTargetRequest> targetCaptor =
        ArgumentCaptor.forClass(EnvironmentNodeRpc.WorkspaceTargetRequest.class);
    verify(rpc)
        .call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_ARM_REBUILD),
            targetCaptor.capture(),
            eq(Duration.ofSeconds(28)));
    assertEquals(STAMP.environmentId().value(), targetCaptor.getValue().environmentId());
    assertEquals(STAMP.daemonInstanceId(), targetCaptor.getValue().daemonInstanceId());
    assertEquals(SESSION, targetCaptor.getValue().sessionId());
    assertEquals(THREAD, targetCaptor.getValue().threadId());
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.armRebuild(TARGET)).reason());

    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_REBUILD),
            any(EnvironmentNodeRpc.WorkspaceRebuildRequest.class),
            eq(Duration.ofSeconds(28))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceCommitResponse(COMMIT))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceCommitResponse("bad"))
        .thenThrow(new NodeRpc.Failure(HostWorkspace.WORKSPACE_REBUILD_TICKET, "raw /secret"));
    assertEquals(COMMIT, service.rebuild(TARGET, TICKET));
    ArgumentCaptor<EnvironmentNodeRpc.WorkspaceRebuildRequest> rebuildCaptor =
        ArgumentCaptor.forClass(EnvironmentNodeRpc.WorkspaceRebuildRequest.class);
    verify(rpc)
        .call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_REBUILD),
            rebuildCaptor.capture(),
            eq(Duration.ofSeconds(28)));
    assertEquals(TICKET, rebuildCaptor.getValue().ticket());
    assertEquals(STAMP.daemonInstanceId(), rebuildCaptor.getValue().daemonInstanceId());
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.rebuild(TARGET, TICKET)).reason());
    DomainException rejected =
        assertThrows(DomainException.class, () -> service.rebuild(TARGET, TICKET));
    assertEquals(HostWorkspace.WORKSPACE_REBUILD_TICKET, rejected.reason());
    assertFalse(rejected.getMessage().contains("/secret"));

    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_FENCE_REBUILD),
            any(EnvironmentNodeRpc.WorkspaceTargetRequest.class),
            eq(Duration.ofSeconds(28))))
        .thenReturn(Boolean.TRUE)
        .thenReturn(Boolean.FALSE)
        .thenReturn(null);
    service.fenceRebuild(TARGET);
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.fenceRebuild(TARGET)).reason());
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.fenceRebuild(TARGET)).reason());
    verify(routes, times(3)).requireCurrent(STAMP);

    var deletion =
        new EnvironmentNodeRpc.WorkspaceDeleteRequest(
            STAMP.environmentId().value(),
            STAMP.daemonInstanceId(),
            TARGET.sessionId(),
            TARGET.threadId(),
            true);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_DELETE_MANAGED),
            eq(deletion),
            eq(Duration.ofSeconds(28))))
        .thenReturn(Boolean.TRUE)
        .thenReturn(Boolean.FALSE);
    service.deleteManaged(TARGET, true);
    assertThrows(DomainException.class, () -> service.deleteManaged(TARGET, true));

    // Post-RPC owner/stamp change rejects the result instead of returning stale success.
    doThrow(EnvironmentHostQueries.stale("moved")).when(routes).requireCurrent(STAMP);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.WORKSPACE_ARM_REBUILD),
            any(EnvironmentNodeRpc.WorkspaceTargetRequest.class),
            eq(Duration.ofSeconds(28))))
        .thenReturn(new EnvironmentNodeRpc.WorkspaceTicketResponse(TICKET));
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        assertThrows(DomainException.class, () -> service.armRebuild(TARGET)).reason());

    // Local route uses local adapter without NodeRpc, and null ticket never routes.
    doReturn(ClusterOwnerRoute.local(OWNER)).when(routes).route(STAMP);
    when(local.armRebuild(TARGET)).thenReturn(TICKET);
    when(local.rebuild(TARGET, TICKET)).thenReturn(COMMIT);
    assertEquals(TICKET, service.armRebuild(TARGET));
    assertEquals(COMMIT, service.rebuild(TARGET, TICKET));
    service.fenceRebuild(TARGET);
    verify(local).fenceRebuild(TARGET);
    service.deleteManaged(TARGET, false);
    verify(local).deleteManaged(TARGET, false);
    assertThrows(DomainException.class, () -> service.rebuild(TARGET, null));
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
