package fun.fengwk.kkstudio.web.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;

class EnvironmentNodeRpcHandlerTest {

  private static final UUID ENVIRONMENT = UUID.randomUUID();
  private static final UUID DAEMON = UUID.randomUUID();
  private static final UUID PEER = UUID.randomUUID();

  @Test
  void registersTypedProceduresAndExecutesReadOnlyHostQueryOnlyOnCurrentLocalOwner()
      throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentUpdateService updates = mock(EnvironmentUpdateService.class);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
    EnvironmentHostPreparationAdapter adapter = mock(EnvironmentHostPreparationAdapter.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServer = mock(ObjectProvider.class);
    var handler =
        new EnvironmentNodeRpcHandler(rpc, updates, nodes, daemonServer, hostRoutes, adapter);
    var stamp = new HostStamp(EnvironmentId.of(ENVIRONMENT), DAEMON);
    when(adapter.directory(stamp, "/work", EnvironmentHostQueries.DirectoryUse.SESSION_CREATE))
        .thenReturn(true);

    assertTrue(
        handler.directory(
            new EnvironmentNodeRpc.DirectoryRequest(
                ENVIRONMENT, DAEMON, "/work", EnvironmentHostQueries.DirectoryUse.SESSION_CREATE)));

    verify(rpc).register(eq(EnvironmentNodeRpc.RUNTIME_STATUS), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.START_UPDATE), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.DIRECTORY), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.DIRECTORIES), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.AGENT_CONTEXT), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.LOCAL_RUNTIME), any());
    verify(rpc).register(eq(EnvironmentNodeRpc.LOCAL_MODELS), any());
    verify(hostRoutes, times(2)).requireLocal(stamp);
    verify(adapter).directory(stamp, "/work", EnvironmentHostQueries.DirectoryUse.SESSION_CREATE);
  }

  @Test
  void rechecksDaemonFenceAfterQueryAndReturnsDomainDiscriminator() {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
    EnvironmentHostPreparationAdapter adapter = mock(EnvironmentHostPreparationAdapter.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            mock(ClusterNodeRegistry.class),
            mock(ObjectProvider.class),
            hostRoutes,
            adapter);
    var stamp = new HostStamp(EnvironmentId.of(ENVIRONMENT), DAEMON);
    when(adapter.directory(stamp, "/work", EnvironmentHostQueries.DirectoryUse.FORK))
        .thenReturn(true);
    doNothing()
        .doThrow(EnvironmentHostQueries.stale("new daemon"))
        .when(hostRoutes)
        .requireLocal(stamp);

    NodeRpc.Failure failure =
        assertThrows(
            NodeRpc.Failure.class,
            () ->
                handler.directory(
                    new EnvironmentNodeRpc.DirectoryRequest(
                        ENVIRONMENT, DAEMON, "/work", EnvironmentHostQueries.DirectoryUse.FORK)));

    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, failure.code());
    verify(adapter).directory(stamp, "/work", EnvironmentHostQueries.DirectoryUse.FORK);
  }

  @Test
  void localModelsRequestIsValidatedAndServedByCurrentOwner() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
    EnvironmentHostPreparationAdapter adapter = mock(EnvironmentHostPreparationAdapter.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            mock(ClusterNodeRegistry.class),
            mock(ObjectProvider.class),
            hostRoutes,
            adapter);
    var stamp = new HostStamp(EnvironmentId.of(ENVIRONMENT), DAEMON);
    var result = LocalModelList.newBuilder().setKind(LocalModelList.Kind.OK).build();
    var response = EnvironmentNodeRpc.LocalModelsResponse.from(result);
    when(adapter.localModels(stamp, "claude", "/work")).thenReturn(result);

    assertEquals(
        response,
        handler.localModels(
            new EnvironmentNodeRpc.LocalModelsRequest(ENVIRONMENT, DAEMON, "claude", "/work")));

    verify(rpc).register(eq(EnvironmentNodeRpc.LOCAL_MODELS), any());
    verify(adapter).localModels(stamp, "claude", "/work");
    verify(hostRoutes, times(2)).requireLocal(stamp);

    NodeRpc.Failure invalid =
        assertThrows(
            NodeRpc.Failure.class,
            () ->
                handler.localModels(
                    new EnvironmentNodeRpc.LocalModelsRequest(ENVIRONMENT, DAEMON, "", "/work")));
    assertEquals("validation", invalid.code());
  }

  @Test
  void runtimeRequestsMustTargetThisNodeOwner() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            nodes,
            mock(ObjectProvider.class),
            mock(EnvironmentHostRoutes.class),
            mock(EnvironmentHostPreparationAdapter.class));
    when(nodes.runtimeRoute(EnvironmentId.of(ENVIRONMENT)))
        .thenReturn(
            Optional.of(ClusterOwnerRoute.remote(PEER, URI.create("https://other.invalid"))));

    NodeRpc.Failure failure =
        assertThrows(
            NodeRpc.Failure.class,
            () -> handler.runtimeStatus(new EnvironmentNodeRpc.EnvironmentRequest(ENVIRONMENT)));

    assertEquals("ENVIRONMENT_UNAVAILABLE", failure.code());
  }
}
