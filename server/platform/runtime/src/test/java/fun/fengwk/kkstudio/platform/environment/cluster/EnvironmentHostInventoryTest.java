package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryItem;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

class EnvironmentHostInventoryTest {

  private static final HostStamp STAMP =
      new HostStamp(EnvironmentId.of(UUID.randomUUID()), UUID.randomUUID());
  private static final UUID OWNER = UUID.randomUUID();
  private static final String CWD = "/host/work space";

  private final EnvironmentDaemonServer daemons = mock(EnvironmentDaemonServer.class);
  private final EnvironmentHostRoutes routes = mock(EnvironmentHostRoutes.class);
  private final EnvironmentHostPreparationAdapter adapter =
      new EnvironmentHostPreparationAdapter(
          daemons, routes, new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT));

  @Test
  void localInventoryUsesTurnlessRequestAndBoundedDaemonTimeout() throws Exception {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    var result =
        LocalInventoryResult.newBuilder()
            .setKind(LocalInventoryResult.Kind.OK)
            .setPartial(true)
            .addItems(
                LocalInventoryItem.newBuilder().setName("review").setDescription("Review code"))
            .build();
    when(client.exchange(any(), any()))
        .thenAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              assertEquals(Duration.ofSeconds(15), invocation.getArgument(1));
              assertTrue(request.getRunId().isEmpty());
              assertTrue(request.hasInventory());
              assertEquals("claude", request.getInventory().getRuntime());
              assertEquals(CWD, request.getInventory().getCwd());
              assertEquals("skills", request.getInventory().getKind());
              return CompletableFuture.completedFuture(
                  LocalTurnResult.newBuilder()
                      .setRequestId(request.getRequestId())
                      .setInventory(result)
                      .build());
            });

    assertEquals(result, adapter.inventory(STAMP, "claude", CWD, "skills"));
  }

  @Test
  void localInventoryRejectsDaemonFailureOrMissingResult() {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    when(client.exchange(any(), any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                LocalTurnResult.newBuilder()
                    .setRequestId("other")
                    .setErrorCode("INVENTORY_FAILED")
                    .build()));
    var failure =
        assertThrows(DomainException.class, () -> adapter.inventory(STAMP, "claude", CWD, "tools"));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE, failure.reason());
  }

  @Test
  void routesLocalInventoryThroughRemoteOwnerRpc() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER, URI.create("https://unused.invalid"));
    var result =
        LocalInventoryResult.newBuilder()
            .setKind(LocalInventoryResult.Kind.OK)
            .setPartial(true)
            .addItems(LocalInventoryItem.newBuilder().setName("Read").setDescription("Read file"))
            .build();
    var rpc = mock(NodeRpc.class);
    var local = mock(EnvironmentHostPreparationAdapter.class);
    var routing = new EnvironmentHostPreparationRoutingService(routes, local, rpc);
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.LOCAL_INVENTORY),
            any(EnvironmentNodeRpc.LocalInventoryRequest.class),
            eq(Duration.ofSeconds(17))))
        .thenAnswer(
            call -> {
              var mapper = JsonValues.strictBuilder(JsonMapper.builder()).build();
              var response = EnvironmentNodeRpc.LocalInventoryResponse.from(result);
              return mapper.readValue(
                  mapper.writeValueAsBytes(response),
                  EnvironmentNodeRpc.LOCAL_INVENTORY.response());
            });

    assertEquals(result, routing.inventory(STAMP, "claude", CWD, "tools"));

    verify(rpc)
        .call(
            OWNER,
            EnvironmentNodeRpc.LOCAL_INVENTORY,
            new EnvironmentNodeRpc.LocalInventoryRequest(
                STAMP.environmentId().value(), STAMP.daemonInstanceId(), "claude", CWD, "tools"),
            Duration.ofSeconds(17));
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).inventory(any(), any(), any(), any());
  }

  @Test
  void localInventoryRpcIsValidatedAndServedByCurrentOwner() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    EnvironmentHostRoutes hostRoutes = mock(EnvironmentHostRoutes.class);
    EnvironmentHostPreparationAdapter host = mock(EnvironmentHostPreparationAdapter.class);
    var handler =
        new EnvironmentNodeRpcHandler(
            rpc,
            mock(EnvironmentUpdateService.class),
            mock(EnvironmentOwnerRoutes.class),
            mock(ObjectProvider.class),
            hostRoutes,
            host);
    var stamp = new HostStamp(STAMP.environmentId(), STAMP.daemonInstanceId());
    var result =
        LocalInventoryResult.newBuilder()
            .setKind(LocalInventoryResult.Kind.OK)
            .addItems(LocalInventoryItem.newBuilder().setName("review"))
            .build();
    when(host.inventory(stamp, "claude", "/work", "skills")).thenReturn(result);

    var response =
        handler.localInventory(
            new EnvironmentNodeRpc.LocalInventoryRequest(
                STAMP.environmentId().value(),
                STAMP.daemonInstanceId(),
                "claude",
                "/work",
                "skills"));
    assertEquals(EnvironmentNodeRpc.LocalInventoryResponse.from(result), response);
    verify(rpc).register(eq(EnvironmentNodeRpc.LOCAL_INVENTORY), any());
    verify(host).inventory(stamp, "claude", "/work", "skills");
    verify(hostRoutes, times(2)).requireLocal(stamp);

    for (EnvironmentNodeRpc.LocalInventoryRequest invalid :
        new EnvironmentNodeRpc.LocalInventoryRequest[] {
          new EnvironmentNodeRpc.LocalInventoryRequest(
              STAMP.environmentId().value(),
              STAMP.daemonInstanceId(),
              "claude",
              "relative",
              "skills"),
          new EnvironmentNodeRpc.LocalInventoryRequest(
              STAMP.environmentId().value(),
              STAMP.daemonInstanceId(),
              "claude",
              "/work",
              "secrets"),
          new EnvironmentNodeRpc.LocalInventoryRequest(
              STAMP.environmentId().value(), STAMP.daemonInstanceId(), "", "/work", "skills")
        }) {
      NodeRpc.Failure failure =
          assertThrows(NodeRpc.Failure.class, () -> handler.localInventory(invalid));
      assertEquals("validation", failure.code());
    }
  }
}
