package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsRequestDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsResultDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class EnvironmentSkillsRoutingServiceTest {

  private static final HostStamp STAMP =
      new HostStamp(EnvironmentId.parse("11111111-1111-1111-1111-111111111111"), UUID.randomUUID());
  private static final UUID OWNER = UUID.randomUUID();
  private static final EnvironmentSkillsRequestDTO LIST =
      new EnvironmentSkillsRequestDTO("list", null, null, null, null, null, null);

  private final EnvironmentHostRoutes routes = mock(EnvironmentHostRoutes.class);
  private final EnvironmentHostPreparationAdapter local =
      mock(EnvironmentHostPreparationAdapter.class);
  private final NodeRpc rpc = mock(NodeRpc.class);
  private final EnvironmentSkillsRoutingService service =
      new EnvironmentSkillsRoutingService(routes, local, rpc);

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void executesLocalSkillsAndReturnsTypedResult() throws IOException {
    when(routes.ready(STAMP.environmentId())).thenReturn(Optional.of(STAMP));
    when(routes.route(STAMP)).thenReturn(ClusterOwnerRoute.local(OWNER));
    when(local.executeSkills(STAMP, "{\"action\":\"list\"}", Duration.ofSeconds(30)))
        .thenReturn(
            "{\"items\":[{\"name\":\"review\",\"status\":\"installed\","
                + "\"contentHash\":\"sha256:abc\"}]}");

    EnvironmentSkillsResultDTO result = service.execute(STAMP.environmentId(), LIST);

    assertEquals(
        List.of(
            new EnvironmentSkillDTO(
                "review", null, null, null, null, null, "sha256:abc", null, "installed")),
        result.items());
    verify(routes).requireLocal(STAMP);
    verify(rpc, never()).call(any(), any(), any(), any());
  }

  @Test
  void encodesAllFieldsAndRoutesRemoteOwnerRpcWithWriteBudget() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER, URI.create("https://unused.invalid"));
    var request =
        new EnvironmentSkillsRequestDTO(
            "add",
            "https://example.test/repo.git",
            "refs/heads/main",
            "0123456789abcdef",
            List.of("review", "制图"),
            List.of("*"),
            Map.of("b", "sha256:2", "a", "sha256:1"));
    String encoded =
        "{\"action\":\"add\",\"repository\":\"https://example.test/repo.git\","
            + "\"ref\":\"refs/heads/main\",\"commit\":\"0123456789abcdef\","
            + "\"names\":[\"review\",\"制图\"],\"patterns\":[\"*\"],"
            + "\"expected\":{\"a\":\"sha256:1\",\"b\":\"sha256:2\"}}";
    when(routes.ready(STAMP.environmentId())).thenReturn(Optional.of(STAMP));
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.SKILLS),
            eq(
                new EnvironmentNodeRpc.SkillsRequest(
                    STAMP.environmentId().value(), STAMP.daemonInstanceId(), encoded)),
            eq(Duration.ofSeconds(120))))
        .thenReturn(new EnvironmentNodeRpc.SkillsResponse("{\"items\":[]}"));

    EnvironmentSkillsResultDTO result = service.execute(STAMP.environmentId(), request);

    assertEquals(List.of(), result.items());
    verify(routes).requireCurrent(STAMP);
    verify(local, never()).executeSkills(any(), any(), any());
  }

  @Test
  void usesReadBudgetForRemoteReads() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER, URI.create("https://unused.invalid"));
    when(routes.ready(STAMP.environmentId())).thenReturn(Optional.of(STAMP));
    when(routes.route(STAMP)).thenReturn(remote);
    when(rpc.call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.SKILLS),
            any(EnvironmentNodeRpc.SkillsRequest.class),
            eq(Duration.ofSeconds(30))))
        .thenReturn(new EnvironmentNodeRpc.SkillsResponse("{\"items\":[]}"));

    assertEquals(List.of(), service.execute(STAMP.environmentId(), LIST).items());
    verify(rpc)
        .call(
            eq(OWNER),
            eq(EnvironmentNodeRpc.SKILLS),
            any(EnvironmentNodeRpc.SkillsRequest.class),
            eq(Duration.ofSeconds(30)));
  }

  @Test
  void rejectsInvalidRequestsBeforeRouting() throws IOException {
    for (EnvironmentSkillsRequestDTO invalid :
        List.of(
            new EnvironmentSkillsRequestDTO("unknown", null, null, null, null, null, null),
            new EnvironmentSkillsRequestDTO("list", " ", null, null, null, null, null),
            new EnvironmentSkillsRequestDTO(
                "list", null, null, null, List.of("bad\nname"), null, null),
            new EnvironmentSkillsRequestDTO(
                "list", null, null, null, null, null, Map.of("a", " ")))) {
      DomainException failure =
          assertThrows(
              DomainException.class, () -> service.execute(STAMP.environmentId(), invalid));
      assertEquals(DomainErrorCode.VALIDATION, failure.code());
    }
    verify(routes, never()).route(any());
    verify(routes, never()).ready(any());
    verify(rpc, never()).call(any(), any(), any(), any());
    verify(local, never()).executeSkills(any(), any(), any());
  }

  @Test
  void rejectsOperationInsideTransactionBeforeRouting() throws IOException {
    TransactionSynchronizationManager.initSynchronization();
    assertThrows(IllegalStateException.class, () -> service.execute(STAMP.environmentId(), LIST));
    verify(routes, never()).ready(any());
    verify(rpc, never()).call(any(), any(), any(), any());
  }

  @Test
  void mapsRemoteFailuresAndInvalidResultsWithoutReplay() throws IOException {
    var remote = ClusterOwnerRoute.remote(OWNER, URI.create("https://unused.invalid"));
    when(routes.ready(STAMP.environmentId())).thenReturn(Optional.of(STAMP));
    when(routes.route(STAMP)).thenReturn(remote);

    doThrow(new NodeRpc.Failure("SOURCE_CHANGED", "branch moved"))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException conflict =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.CONFLICT, conflict.code());
    assertEquals("SOURCE_CHANGED", conflict.reason());

    doThrow(new NodeRpc.Failure("validation", "bad request"))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException validation =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.VALIDATION, validation.code());

    doThrow(new NodeRpc.Failure(EnvironmentHostQueries.HOST_PREPARATION_STALE, "stale"))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException stale =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.CONFLICT, stale.code());
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, stale.reason());

    doThrow(new NodeRpc.Unavailable(false, new IOException("offline")))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException offline =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.UNAVAILABLE, offline.code());

    doThrow(new NodeRpc.Unavailable(true, new SocketTimeoutException("timed out")))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException timedOut =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.UNAVAILABLE, timedOut.code());
    assertEquals("SKILLS_TIMEOUT", timedOut.reason());
    verify(rpc, times(5)).call(any(), any(), any(), any());

    doReturn(new EnvironmentNodeRpc.SkillsResponse("{\"items\":[{\"name\":\"review\"}]}"))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException invalid =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.UPSTREAM_FAILED, invalid.code());

    doReturn(new EnvironmentNodeRpc.SkillsResponse("{\"items\":[{\"name\":1,\"status\":\"x\"}]}"))
        .when(rpc)
        .call(any(), any(), any(), any());
    DomainException wrongType =
        assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
    assertEquals(DomainErrorCode.UPSTREAM_FAILED, wrongType.code());

    for (String malformed :
        List.of(
            "null",
            "[]",
            "\"text\"",
            "{}",
            "{\"items\":[],\"items\":[]}",
            "{\"items\":[]} {}",
            "{\"items\":[],\"unknown\":true}")) {
      doReturn(new EnvironmentNodeRpc.SkillsResponse(malformed))
          .when(rpc)
          .call(any(), any(), any(), any());
      DomainException rejected =
          assertThrows(DomainException.class, () -> service.execute(STAMP.environmentId(), LIST));
      assertEquals(DomainErrorCode.UPSTREAM_FAILED, rejected.code());
    }
  }
}
