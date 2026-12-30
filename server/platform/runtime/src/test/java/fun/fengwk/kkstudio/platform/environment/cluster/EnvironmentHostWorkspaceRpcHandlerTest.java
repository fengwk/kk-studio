package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

class EnvironmentHostWorkspaceRpcHandlerTest {

  private static final Long ENV = TestIds.id(153);
  private static final UUID DAEMON = UUID.randomUUID();
  private static final Long SESSION = TestIds.id(154);
  private static final Long THREAD = TestIds.id(155);
  private static final UUID TICKET = UUID.randomUUID();
  private static final String COMMIT = "c".repeat(40);

  private final NodeRpc rpc = mock(NodeRpc.class);
  private final EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
  private final EnvironmentDaemonServer daemons = mock(EnvironmentDaemonServer.class);
  private final EnvironmentCapabilityExecutionHandle handle =
      mock(EnvironmentCapabilityExecutionHandle.class);
  private final EnvironmentHostWorkspaceAdapter adapter =
      new EnvironmentHostWorkspaceAdapter(daemons);
  private final EnvironmentHostWorkspaceRpcHandler handler =
      new EnvironmentHostWorkspaceRpcHandler(rpc, hostRoutes, adapter);

  @Test
  void registersAllWorkspaceProceduresOnNodeRpc() {
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_AVAILABLE), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_PREPARE), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_FORK), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_INSPECT), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_SNAPSHOT), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_CAPTURE_READ_ONLY), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_ARM_REBUILD), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_REBUILD), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_FENCE_REBUILD), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_DELETE_MANAGED), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_MERGE_BASE), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_DIFF), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.WORKSPACE_READ), any());
  }

  @Test
  void readOnlyCaptureUsesFencedOwnerAndDistinctAdapterMethod() throws Exception {
    var stamp = new HostStamp(EnvironmentId.of(ENV), DAEMON);
    var local = mock(EnvironmentHostWorkspaceAdapter.class);
    var receiver = new EnvironmentHostWorkspaceRpcHandler(mock(NodeRpc.class), hostRoutes, local);
    var target = new HostWorkspace.Target(stamp, SESSION, THREAD);
    when(local.captureReadOnly(target, TICKET)).thenReturn(COMMIT);
    var request =
        new EnvironmentNodeRpc.WorkspaceSnapshotRequest(ENV, DAEMON, SESSION, THREAD, TICKET);
    assertEquals(COMMIT, receiver.snapshot(request, true).commit());
    verify(hostRoutes, times(2)).requireLocal(stamp);
  }

  @Test
  void servesHappyPathWithPreAndPostLocalOwnershipFencesAndSerializableRecords() throws Exception {
    var stamp = new HostStamp(EnvironmentId.of(ENV), DAEMON);
    reply(false, "{\"directory\":\"/managed/a\",\"commit\":\"" + COMMIT + "\"}");
    var prepared =
        handler.prepare(
            new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, SESSION, THREAD));
    assertEquals(new HostWorkspace.Checkout("/managed/a", COMMIT), prepared);
    verify(hostRoutes, times(2)).requireLocal(stamp);

    byte[] data = "bytes\0ok".getBytes(StandardCharsets.UTF_8);
    reply(
        false,
        "{\"size\":"
            + data.length
            + ",\"data\":\""
            + Base64.getEncoder().encodeToString(data)
            + "\"}");
    var read =
        handler.read(
            new EnvironmentNodeRpc.WorkspaceReadRequest(ENV, DAEMON, SESSION, COMMIT, "a.bin", 64));
    assertArrayEquals(data, read.data());

    reply(false, "{\"commit\":null}");
    var merged =
        handler.mergeBase(
            new EnvironmentNodeRpc.WorkspaceMergeBaseRequest(
                ENV, DAEMON, SESSION, COMMIT, "d".repeat(40)));
    assertTrue(merged.commit().isNull());

    var mapper = JsonValues.strictBuilder(JsonMapper.builder()).build();
    byte[] encoded = mapper.writeValueAsBytes(read);
    var decoded = mapper.readValue(encoded, EnvironmentNodeRpc.WorkspaceReadResponse.class);
    assertArrayEquals(read.data(), decoded.data());
    var mergedDecoded =
        mapper.readValue(
            mapper.writeValueAsBytes(merged), EnvironmentNodeRpc.WorkspaceMergeBaseResponse.class);
    assertTrue(mergedDecoded.commit().isNull());
    var directExplicit =
        mapper.readValue("{\"commit\":null}", EnvironmentNodeRpc.WorkspaceMergeBaseResponse.class);
    assertTrue(directExplicit.commit().isNull());

    byte[] emptyBytes = new byte[0];
    var emptyRoundTrip =
        mapper.readValue(
            mapper.writeValueAsBytes(new EnvironmentNodeRpc.WorkspaceReadResponse(emptyBytes)),
            EnvironmentNodeRpc.WorkspaceReadResponse.class);
    assertArrayEquals(new byte[0], emptyRoundTrip.data());
    byte[] statusJson =
        mapper.writeValueAsBytes(new HostWorkspace.Status("/managed/a", null, "NOT_PREPARED"));
    assertEquals(
        new HostWorkspace.Status("/managed/a", null, "NOT_PREPARED"),
        mapper.readValue(statusJson, HostWorkspace.Status.class));

    reply(false, "{\"ticket\":\"" + TICKET + "\"}");
    var targetRequest = new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, SESSION, THREAD);
    assertEquals(TICKET, handler.armRebuild(targetRequest).ticket());

    reply(false, "{\"commit\":\"" + COMMIT + "\"}");
    var rebuildRequest =
        new EnvironmentNodeRpc.WorkspaceRebuildRequest(ENV, DAEMON, SESSION, THREAD, TICKET);
    assertEquals(COMMIT, handler.rebuild(rebuildRequest).commit());
    var rebuildDecoded =
        mapper.readValue(
            mapper.writeValueAsBytes(rebuildRequest),
            EnvironmentNodeRpc.WorkspaceRebuildRequest.class);
    assertEquals(TICKET, rebuildDecoded.ticket());

    reply(false, "{}");
    assertEquals(Boolean.TRUE, handler.fenceRebuild(targetRequest));
    var deletion =
        new EnvironmentNodeRpc.WorkspaceDeleteRequest(ENV, DAEMON, SESSION, THREAD, false);
    assertEquals(Boolean.TRUE, handler.deleteManaged(deletion));
    verifyBad(
        () ->
            handler.deleteManaged(
                new EnvironmentNodeRpc.WorkspaceDeleteRequest(ENV, DAEMON, SESSION, THREAD, null)));
  }

  @Test
  void rebuildTicketAndFenceRejectMalformedOrStaleOwnerBeforeOrAfterDaemon() throws Exception {
    verifyBad(
        () ->
            handler.rebuild(
                new EnvironmentNodeRpc.WorkspaceRebuildRequest(
                    ENV, DAEMON, SESSION, THREAD, null)));
    verifyBad(() -> handler.rebuild(null));
    verifyBad(
        () ->
            handler.armRebuild(
                new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, null, THREAD)));
    verifyBad(
        () ->
            handler.fenceRebuild(
                new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, SESSION, null)));
    verifyBad(() -> handler.fenceRebuild(null));
    verifyNoInteractions(daemons);

    var stamp = new HostStamp(EnvironmentId.of(ENV), DAEMON);
    var targetRequest = new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, SESSION, THREAD);
    doNothing().doThrow(EnvironmentHostQueries.stale("moved")).when(hostRoutes).requireLocal(stamp);
    reply(false, "{\"ticket\":\"" + TICKET + "\"}");
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        assertThrows(NodeRpc.Failure.class, () -> handler.armRebuild(targetRequest)).code());
  }

  @Test
  void malformedArgumentsNeverReachDaemon() {
    verifyBad(
        () ->
            handler.fork(
                new EnvironmentNodeRpc.WorkspaceForkRequest(
                    ENV, DAEMON, SESSION, THREAD, "short")));
    verifyBad(
        () ->
            handler.read(
                new EnvironmentNodeRpc.WorkspaceReadRequest(
                    ENV, DAEMON, SESSION, COMMIT, "a.txt", HostWorkspace.MAX_READ_BYTES + 1)));
    verifyBad(
        () ->
            handler.prepare(
                new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, null, THREAD)));
    verifyBad(() -> handler.inspect(null));
    verifyNoInteractions(daemons);
  }

  @Test
  void nonLocalOwnerIsRejectedBeforeTouchingDaemon() {
    var stamp = new HostStamp(EnvironmentId.of(ENV), DAEMON);
    doThrow(EnvironmentHostQueries.stale("not owner")).when(hostRoutes).requireLocal(stamp);
    var request = new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, SESSION, THREAD);
    NodeRpc.Failure stale = assertThrows(NodeRpc.Failure.class, () -> handler.inspect(request));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, stale.code());
    verifyNoInteractions(daemons);
  }

  @Test
  void postCallFenceChangeRejectsResultAfterSuccessfulWorkspaceCall() throws Exception {
    var stamp = new HostStamp(EnvironmentId.of(ENV), DAEMON);
    doNothing().doThrow(EnvironmentHostQueries.stale("moved")).when(hostRoutes).requireLocal(stamp);
    reply(
        false,
        "{\"directory\":\"/managed/a\",\"commit\":\"" + COMMIT + "\",\"unavailableReason\":null}");
    var request = new EnvironmentNodeRpc.WorkspaceTargetRequest(ENV, DAEMON, SESSION, THREAD);
    NodeRpc.Failure failure = assertThrows(NodeRpc.Failure.class, () -> handler.inspect(request));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, failure.code());
  }

  @Test
  void daemonCommitFailureCrossesRpcBoundaryWithStableCodeAndCleanMessage() throws Exception {
    when(daemons.invokeOnReadyInstance(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest req = invocation.getArgument(2);
              invocation
                  .getArgument(3, EnvironmentCapabilityExecutionListener.class)
                  .onComplete(
                      new EnvironmentCapabilityResult(
                          req.call().id(),
                          List.of(new TextResultContent("fatal: commit /private/path missing")),
                          true,
                          "{\"code\":\"WORKSPACE_COMMIT_UNAVAILABLE\"}"));
              return handle;
            });
    var request =
        new EnvironmentNodeRpc.WorkspaceDiffRequest(ENV, DAEMON, SESSION, COMMIT, "d".repeat(40));
    NodeRpc.Failure failure = assertThrows(NodeRpc.Failure.class, () -> handler.diff(request));
    assertEquals(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, failure.code());
    assertFalse(failure.getMessage().contains("/private"));
    assertFalse(failure.getMessage().contains("fatal:"));
  }

  private void verifyBad(ThrowingCall call) {
    NodeRpc.Failure failure = assertThrows(NodeRpc.Failure.class, call::run);
    assertEquals("validation", failure.code());
  }

  private void reply(boolean error, String details) {
    when(daemons.invokeOnReadyInstance(eq(EnvironmentId.of(ENV)), eq(DAEMON), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
              invocation
                  .getArgument(3, EnvironmentCapabilityExecutionListener.class)
                  .onComplete(
                      new EnvironmentCapabilityResult(
                          request.call().id(), List.of(), error, details));
              return handle;
            });
  }

  @FunctionalInterface
  private interface ThrowingCall {
    Object run() throws Exception;
  }
}
