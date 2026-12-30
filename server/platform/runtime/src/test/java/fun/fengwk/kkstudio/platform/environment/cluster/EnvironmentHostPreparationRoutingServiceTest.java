package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModel;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

class EnvironmentHostPreparationRoutingServiceTest {

  private static final HostStamp STAMP = new HostStamp(EnvironmentId.parse("1"), UUID.randomUUID());
  private static final UUID OWNER = TestIds.key(144);

  private final EnvironmentHostRoutes routes = mock(EnvironmentHostRoutes.class);
  private final EnvironmentHostPreparationAdapter local =
      mock(EnvironmentHostPreparationAdapter.class);
  private final NodeRpc rpc = mock(NodeRpc.class);
  private final EnvironmentHostPreparationRoutingService service =
      new EnvironmentHostPreparationRoutingService(routes, local, rpc);

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @ParameterizedTest
  @CsvSource({"SESSION_CREATE,17", "FORK,12"})
  void remoteDirectoryProbeAllowsTheOwnerCapabilityTimeoutPlusRpcOverhead(
      DirectoryUse use, long seconds) throws IOException {
    var request =
        new EnvironmentNodeRpc.DirectoryRequest(
            STAMP.environmentId().value(), STAMP.daemonInstanceId(), "/work", use);
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    when(rpc.call(OWNER, EnvironmentNodeRpc.DIRECTORY, request, Duration.ofSeconds(seconds)))
        .thenReturn(true);

    assertTrue(service.directory(STAMP, "/work", use));
  }

  @Test
  void sendsBoundedReadOnlyQueryToStampedOwnerAndRechecksTheFence() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER);
    var input = new HostDirectoryQuery("/work", null);
    var page = new HostDirectoryPage("/work", "/", List.of("/"), List.of("child"), false);
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.DIRECTORIES),
            any(EnvironmentNodeRpc.DirectoriesRequest.class),
            eq(Duration.ofSeconds(17))))
        .thenReturn(page);

    assertEquals(page, service.directories(STAMP, input));

    verify(rpc)
        .call(
            OWNER,
            EnvironmentNodeRpc.DIRECTORIES,
            new EnvironmentNodeRpc.DirectoriesRequest(
                STAMP.environmentId().value(), STAMP.daemonInstanceId(), input),
            Duration.ofSeconds(17));
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).directories(any(), any());
  }

  @Test
  void routesAgentContextArgumentsToTheRemoteOwnerRpc() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER);
    Long skill = TestIds.id(145);
    List<String> paths = List.of("~/.agents/AGENTS.md", "/work/AGENTS.md");
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.AGENT_CONTEXT),
            any(EnvironmentNodeRpc.AgentContextRequest.class),
            eq(Duration.ofSeconds(17))))
        .thenAnswer(
            call -> {
              var mapper = JsonValues.strictBuilder(JsonMapper.builder()).build();
              EnvironmentNodeRpc.AgentContextRequest request = call.getArgument(2);
              assertEquals(
                  request,
                  mapper.readValue(
                      mapper.writeValueAsBytes(request),
                      EnvironmentNodeRpc.AGENT_CONTEXT.request()));
              return mapper.readValue(
                  mapper.writeValueAsBytes(HostAgentContext.EMPTY),
                  EnvironmentNodeRpc.AGENT_CONTEXT.response());
            });

    assertEquals(
        HostAgentContext.EMPTY,
        service.agentContext(STAMP, "/work", List.of(skill), paths, false, true));

    verify(rpc)
        .call(
            OWNER,
            EnvironmentNodeRpc.AGENT_CONTEXT,
            new EnvironmentNodeRpc.AgentContextRequest(
                STAMP.environmentId().value(),
                STAMP.daemonInstanceId(),
                "/work",
                List.of(skill),
                paths,
                false,
                true),
            Duration.ofSeconds(17));
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).agentContext(any(), any(), any(), any(), anyBoolean(), anyBoolean());
  }

  @Test
  void routesLocalModelListingThroughTheRemoteOwnerRpc() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER);
    var result =
        LocalModelList.newBuilder()
            .setKind(LocalModelList.Kind.OK)
            .addModels(LocalModel.newBuilder().setId("model-a").setDisplayName("Model A"))
            .build();
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.LOCAL_MODELS),
            any(EnvironmentNodeRpc.LocalModelsRequest.class),
            eq(Duration.ofSeconds(17))))
        .thenAnswer(
            call -> {
              var mapper = JsonValues.strictBuilder(JsonMapper.builder()).build();
              var response = EnvironmentNodeRpc.LocalModelsResponse.from(result);
              return mapper.readValue(
                  mapper.writeValueAsBytes(response), EnvironmentNodeRpc.LOCAL_MODELS.response());
            });

    assertEquals(result, service.localModels(STAMP, "claude", "/work"));

    verify(rpc)
        .call(
            OWNER,
            EnvironmentNodeRpc.LOCAL_MODELS,
            new EnvironmentNodeRpc.LocalModelsRequest(
                STAMP.environmentId().value(), STAMP.daemonInstanceId(), "claude", "/work"),
            Duration.ofSeconds(17));
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).localModels(any(), any(), any());
  }

  @Test
  void routesLocalRuntimeProbingThroughTheRemoteOwnerRpc() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER);
    List<EnvironmentLocalRuntimeDTO> runtimes =
        List.of(new EnvironmentLocalRuntimeDTO("claude", "2.1.0", true, true, true, null, false));
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.LOCAL_RUNTIMES),
            any(EnvironmentNodeRpc.LocalRuntimesRequest.class),
            eq(Duration.ofSeconds(30))))
        .thenReturn(new EnvironmentNodeRpc.LocalRuntimesResponse(runtimes));

    assertEquals(runtimes, service.localRuntimes(STAMP));

    verify(rpc)
        .call(
            OWNER,
            EnvironmentNodeRpc.LOCAL_RUNTIMES,
            new EnvironmentNodeRpc.LocalRuntimesRequest(
                STAMP.environmentId().value(), STAMP.daemonInstanceId()),
            Duration.ofSeconds(30));
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).localRuntimes(any());
  }

  @Test
  void rejectsQueriesInsideTransactionBeforeNetworkOrOwnerIo() throws IOException {
    TransactionSynchronizationManager.initSynchronization();
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));

    assertThrows(
        IllegalStateException.class,
        () -> service.directory(STAMP, "/work", DirectoryUse.SESSION_CREATE));

    verify(routes, never()).route(STAMP);
    verify(rpc, never()).call(any(), any(), any(), any());
  }

  @Test
  void refusesSuccessfulEvidenceIfTheCallerSideFenceChangesBeforeConsumption() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    when(rpc.call(eq(OWNER), eq(EnvironmentNodeRpc.DIRECTORY), any(), any())).thenReturn(true);
    doThrow(EnvironmentHostQueries.stale("replacement daemon")).when(routes).requireCurrent(STAMP);

    DomainException failure =
        assertThrows(
            DomainException.class,
            () -> service.directory(STAMP, "/work", DirectoryUse.SESSION_CREATE));

    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, failure.reason());
    verify(rpc).call(eq(OWNER), eq(EnvironmentNodeRpc.DIRECTORY), any(), any());
  }

  @Test
  void staleOwnerFailureRemainsAStaleEvidenceConflict() throws IOException {
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.remote(OWNER));
    when(rpc.call(eq(OWNER), eq(EnvironmentNodeRpc.DIRECTORY), any(), any()))
        .thenThrow(new NodeRpc.Failure(EnvironmentHostQueries.HOST_PREPARATION_STALE, "stale"));

    DomainException failure =
        assertThrows(
            DomainException.class,
            () -> service.directory(STAMP, "/work", DirectoryUse.SESSION_CREATE));

    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, failure.reason());
    verify(routes, never()).requireCurrent(STAMP);
  }
}
