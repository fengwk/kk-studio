package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.DaemonGrantRpc;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

class EnvironmentNodeRpcHandlerTest {

  private static final UUID ENVIRONMENT = UUID.randomUUID();
  private static final UUID DAEMON = UUID.randomUUID();
  private static final UUID PEER = UUID.randomUUID();

  @Test
  void registersTypedProceduresAndExecutesReadOnlyHostQueryOnlyOnCurrentLocalOwner()
      throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentUpdateService updates = mock(EnvironmentUpdateService.class);
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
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
    verify(rpc).register(eq(EnvironmentNodeRpc.LOCAL_RUNTIMES), any());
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
            mock(EnvironmentOwnerRoutes.class),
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
  void agentContextValidatesItsArgumentsAndPassesThemToTheOwnerAdapter() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
    EnvironmentHostPreparationAdapter adapter = mock(EnvironmentHostPreparationAdapter.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            mock(EnvironmentOwnerRoutes.class),
            mock(ObjectProvider.class),
            hostRoutes,
            adapter);
    var stamp = new HostStamp(EnvironmentId.of(ENVIRONMENT), DAEMON);
    UUID skill = UUID.randomUUID();
    List<String> paths = List.of("~/.agents/AGENTS.md", "/work/AGENTS.md");
    when(adapter.agentContext(stamp, "/work", List.of(skill), paths, false, true))
        .thenReturn(HostAgentContext.EMPTY);

    assertEquals(
        HostAgentContext.EMPTY,
        handler.agentContext(
            new EnvironmentNodeRpc.AgentContextRequest(
                ENVIRONMENT, DAEMON, "/work", List.of(skill), paths, false, true)));
    verify(adapter).agentContext(stamp, "/work", List.of(skill), paths, false, true);

    for (var invalid :
        List.of(
            contextRequest(List.of(), null),
            contextRequest(null, paths),
            contextRequest(Collections.singletonList(null), paths),
            contextRequest(Collections.nCopies(129, skill), paths))) {
      NodeRpc.Failure failure =
          assertThrows(NodeRpc.Failure.class, () -> handler.agentContext(invalid));
      assertEquals("validation", failure.code());
    }
    var largest = Stream.generate(UUID::randomUUID).limit(128).toList();
    handler.agentContext(contextRequest(largest, paths));
    verify(adapter).agentContext(stamp, "/work", largest, paths, false, false);
  }

  private static EnvironmentNodeRpc.AgentContextRequest contextRequest(
      List<UUID> skillIds, List<String> paths) {
    return new EnvironmentNodeRpc.AgentContextRequest(
        ENVIRONMENT, DAEMON, "/work", skillIds, paths, false, false);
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
            mock(EnvironmentOwnerRoutes.class),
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
  void localRuntimesAreServedByCurrentOwner() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
    EnvironmentHostPreparationAdapter adapter = mock(EnvironmentHostPreparationAdapter.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            mock(EnvironmentOwnerRoutes.class),
            mock(ObjectProvider.class),
            hostRoutes,
            adapter);
    var stamp = new HostStamp(EnvironmentId.of(ENVIRONMENT), DAEMON);
    var runtimes =
        List.of(new EnvironmentLocalRuntimeDTO("claude", "2.1.0", true, true, true, null));
    when(adapter.localRuntimes(stamp)).thenReturn(runtimes);

    var runtimeResponse =
        handler.localRuntimes(new EnvironmentNodeRpc.LocalRuntimesRequest(ENVIRONMENT, DAEMON));
    assertEquals(runtimes, runtimeResponse.runtimes());
    verify(adapter).localRuntimes(stamp);
    verify(hostRoutes, times(2)).requireLocal(stamp);
  }

  @Test
  void daemonGrantProceduresWaitForRegistryAcknowledgementBeforeReplying() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServer = mock(ObjectProvider.class);
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            nodes,
            daemonServer,
            mock(EnvironmentHostRoutes.class),
            mock(EnvironmentHostPreparationAdapter.class));
    EnvironmentId environment = EnvironmentId.of(ENVIRONMENT);
    var owner =
        new DaemonGrantRegistry.Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    byte[] subjectKey = new byte[32];
    byte[] params = new byte[] {1, 2, 3};
    String reference = UUID.randomUUID().toString();
    var upsert =
        new DaemonGrantRpc.UpsertRequest(
            ENVIRONMENT, DAEMON.toString(), owner, subjectKey, "exec", reference, params);
    var revoke =
        new DaemonGrantRpc.RevokeRequest(
            ENVIRONMENT, DAEMON.toString(), owner.holderId(), "exec", reference);
    var endExecution =
        new DaemonGrantRpc.EndExecutionRequest(ENVIRONMENT, DAEMON.toString(), owner);
    Grant grant =
        Grant.newBuilder()
            .setKey(
                GrantKey.newBuilder()
                    .setSubjectKey(ByteString.copyFrom(subjectKey))
                    .setStreamType("exec")
                    .setReference(reference)
                    .build())
            .setParams(ByteString.copyFrom(params))
            .build();
    when(nodes.route(environment)).thenReturn(Optional.of(ClusterOwnerRoute.local(PEER)));
    when(daemonServer.getIfAvailable()).thenReturn(server);
    when(server.grantRegistry()).thenReturn(registry);
    CompletableFuture<Void> upsertApplied = new CompletableFuture<>();
    CompletableFuture<Void> revokeApplied = new CompletableFuture<>();
    CompletableFuture<Void> executionEnded = new CompletableFuture<>();
    when(registry.upsert(environment, DAEMON.toString(), owner, grant)).thenReturn(upsertApplied);
    when(registry.revoke(eq(environment), eq(DAEMON.toString()), any())).thenReturn(revokeApplied);
    when(registry.endExecutionOwner(environment, DAEMON.toString(), owner))
        .thenReturn(executionEnded);
    var upsertHandler = registeredHandler(rpc, DaemonGrantRpc.UPSERT);
    var revokeHandler = registeredHandler(rpc, DaemonGrantRpc.REVOKE);
    var endExecutionHandler = registeredHandler(rpc, DaemonGrantRpc.END_EXECUTION);

    var upsertReply = invokeAsync(upsertHandler, upsert);
    verify(registry, timeout(1000)).upsert(environment, DAEMON.toString(), owner, grant);
    assertFalse(upsertReply.isDone());
    upsertApplied.complete(null);
    assertTrue(upsertReply.get(1, TimeUnit.SECONDS).applied());

    var revokeReply = invokeAsync(revokeHandler, revoke);
    verify(registry, timeout(1000)).revoke(eq(environment), eq(DAEMON.toString()), any());
    assertFalse(revokeReply.isDone());
    revokeApplied.complete(null);
    assertTrue(revokeReply.get(1, TimeUnit.SECONDS).applied());

    var endExecutionReply = invokeAsync(endExecutionHandler, endExecution);
    verify(registry, timeout(1000)).endExecutionOwner(environment, DAEMON.toString(), owner);
    assertFalse(endExecutionReply.isDone());
    executionEnded.complete(null);
    assertTrue(endExecutionReply.get(1, TimeUnit.SECONDS).applied());

    verify(rpc).register(eq(DaemonGrantRpc.UPSERT), any());
    verify(rpc).register(eq(DaemonGrantRpc.REVOKE), any());
    verify(rpc).register(eq(DaemonGrantRpc.END_EXECUTION), any());
    verify(registry).upsert(environment, DAEMON.toString(), owner, grant);
    verify(registry)
        .revoke(
            eq(environment),
            eq(DAEMON.toString()),
            argThat(
                predicate ->
                    predicate.test(
                            new DaemonGrantRegistry.Entry(
                                environment, DAEMON.toString(), owner, grant))
                        && !predicate.test(
                            new DaemonGrantRegistry.Entry(
                                environment,
                                DAEMON.toString(),
                                new DaemonGrantRegistry.Owner(
                                    owner.userId(), owner.loginSessionId(), UUID.randomUUID()),
                                grant))));
    verify(registry).endExecutionOwner(environment, DAEMON.toString(), owner);
  }

  @Test
  void daemonGrantMutationsRejectRemoteOwnerBeforeLookingUpRegistry() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServer = mock(ObjectProvider.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            nodes,
            daemonServer,
            mock(EnvironmentHostRoutes.class),
            mock(EnvironmentHostPreparationAdapter.class));
    EnvironmentId environment = EnvironmentId.of(ENVIRONMENT);
    var owner =
        new DaemonGrantRegistry.Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    when(nodes.route(environment))
        .thenReturn(
            Optional.of(ClusterOwnerRoute.remote(PEER, URI.create("https://owner.invalid"))));

    NodeRpc.Failure upsertFailure =
        assertThrows(
            NodeRpc.Failure.class,
            () ->
                registeredHandler(rpc, DaemonGrantRpc.UPSERT)
                    .handle(
                        PEER,
                        new DaemonGrantRpc.UpsertRequest(
                            ENVIRONMENT,
                            DAEMON.toString(),
                            owner,
                            new byte[32],
                            "exec",
                            UUID.randomUUID().toString(),
                            new byte[0])));
    NodeRpc.Failure revokeFailure =
        assertThrows(
            NodeRpc.Failure.class,
            () ->
                registeredHandler(rpc, DaemonGrantRpc.REVOKE)
                    .handle(
                        PEER,
                        new DaemonGrantRpc.RevokeRequest(
                            ENVIRONMENT,
                            DAEMON.toString(),
                            owner.holderId(),
                            "exec",
                            UUID.randomUUID().toString())));

    assertEquals("ENVIRONMENT_UNAVAILABLE", upsertFailure.code());
    assertEquals("ENVIRONMENT_UNAVAILABLE", revokeFailure.code());
    verify(daemonServer, never()).getIfAvailable();
  }

  private static <Q> CompletableFuture<DaemonGrantRpc.Ack> invokeAsync(
      NodeRpc.Handler<Q, DaemonGrantRpc.Ack> handler, Q request) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            return handler.handle(PEER, request);
          } catch (IOException failure) {
            throw new CompletionException(failure);
          }
        });
  }

  @SuppressWarnings("unchecked")
  private static <Q, R> NodeRpc.Handler<Q, R> registeredHandler(
      NodeRpc rpc, NodeRpc.Procedure<Q, R> procedure) {
    ArgumentCaptor<NodeRpc.Handler> captor = ArgumentCaptor.forClass(NodeRpc.Handler.class);
    verify(rpc).register(eq(procedure), captor.capture());
    return (NodeRpc.Handler<Q, R>) captor.getValue();
  }

  @Test
  void runtimeRequestsMustTargetThisNodeOwner() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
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
