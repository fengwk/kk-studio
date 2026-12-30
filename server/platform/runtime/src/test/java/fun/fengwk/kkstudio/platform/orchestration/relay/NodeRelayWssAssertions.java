package fun.fengwk.kkstudio.platform.orchestration.relay;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.getField;

import com.google.protobuf.ByteString;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayOpen;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentNodeRpcAssertions;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.BrowserGrants;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouterTest.MuxPair;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Exercises target-owner relay admission and byte transport over the cluster's real WSS carrier.
 */
public final class NodeRelayWssAssertions {
  private static final Long USER = nextId();

  private NodeRelayWssAssertions() {}

  public static void issueExecGrantBeforeRelay(
      NodeMuxConnections origin, NodeMuxConnections owner, ClusterOwnerRoute ownerRoute)
      throws Exception {
    Long actor = nextId();
    Long sourceEnvironmentId = nextId();
    Long targetEnvironmentId = nextId();
    UUID sourceInstanceId = UUID.randomUUID();
    UUID targetInstanceId = UUID.randomUUID();
    UUID generationId = UUID.randomUUID();
    Long executionId = nextId();
    Long controlId = nextId();
    Long spaceId = nextId();
    Long operationId = nextId();
    var sourceDaemon = daemon(sourceEnvironmentId, sourceInstanceId, generationId);
    var targetDaemon = daemon(targetEnvironmentId, targetInstanceId, generationId);
    var route = mock(EnvironmentOwnerRoutes.class);
    when(route.route(any())).thenReturn(Optional.of(ownerRoute));
    var ownerRouteRegistry = mock(EnvironmentOwnerRoutes.class);
    when(ownerRouteRegistry.route(EnvironmentId.of(targetEnvironmentId)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(ownerRoute.nodeInstanceId())));

    var ownerRegistry = mock(DaemonGrantRegistry.class);
    var connectionGrantEntry = new AtomicReference<DaemonGrantRegistry.Entry>();
    var remoteGrant = new AtomicReference<Grant>();
    when(ownerRegistry.upsert(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentId environment = invocation.getArgument(0);
              String instance = invocation.getArgument(1);
              DaemonGrantRegistry.Owner grantOwner = invocation.getArgument(2);
              Grant grant = invocation.getArgument(3);
              remoteGrant.set(grant);
              Grant connectionGrant =
                  Grant.newBuilder()
                      .setKey(
                          GrantKey.newBuilder()
                              .setSubjectKey(grant.getKey().getSubjectKey())
                              .build())
                      .build();
              connectionGrantEntry.set(
                  new DaemonGrantRegistry.Entry(
                      environment, instance, grantOwner, connectionGrant));
              return CompletableFuture.completedFuture(null);
            });
    when(ownerRegistry.find(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentId requestedEnvironment = invocation.getArgument(0);
              String requestedInstance = invocation.getArgument(1);
              @SuppressWarnings("unchecked")
              Predicate<DaemonGrantRegistry.Entry> predicate = invocation.getArgument(2);
              return Optional.ofNullable(connectionGrantEntry.get())
                  .filter(entry -> entry.environmentId().equals(requestedEnvironment))
                  .filter(entry -> entry.daemonInstanceId().equals(requestedInstance))
                  .filter(predicate);
            });
    when(ownerRegistry.endExecutionOwner(any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    var ownerServer = mock(EnvironmentDaemonServer.class);
    when(ownerServer.grantRegistry()).thenReturn(ownerRegistry);

    var targetEnvironment = new Environment();
    var environments = mock(EnvironmentRepository.class);
    when(environments.getById(targetEnvironmentId)).thenReturn(targetEnvironment);
    var destinationGrants = mock(RelayGrants.class);
    when(destinationGrants.readyDaemon(targetEnvironmentId)).thenReturn(targetDaemon);
    var relayConnections = new RelayConnections();
    var destination =
        new RelayTarget(relayConnections, destinationGrants, null, ownerServer, environments);
    new NodeRelayIngress(owner, ownerRouteRegistry, destination);

    var mapper = JsonMapper.builder().build();
    var daemons = Map.of(sourceEnvironmentId, sourceDaemon, targetEnvironmentId, targetDaemon);
    var jdbc = jdbcFor(daemons);
    Execution execution =
        new Execution(
            controlId,
            actor,
            nextId(),
            nextId(),
            nextId(),
            spaceId,
            sourceEnvironmentId,
            "/work",
            null);
    ExecutionLookup lookup =
        id -> id.equals(executionId) ? Optional.of(execution) : Optional.empty();
    var operationKey =
        EnvOperationKey.newBuilder()
            .setKind(EnvOperationKey.Kind.EXEC)
            .setOperationId(operationId)
            .setSourceExecutionId(executionId)
            .setControlId(controlId)
            .build();
    var operation =
        new PostgresqlEnvOperationLedger.Operation(
            operationKey,
            sourceEnvironmentId,
            null,
            targetEnvironmentId,
            targetInstanceId,
            null,
            null,
            "0".repeat(64));
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(operationId)).thenReturn(Optional.of(operation));
    var environmentRegistry = mock(EnvironmentRegistry.class);
    when(environmentRegistry.supportsReadyCapability(any(), any(), any())).thenReturn(true);
    var sourceProvider = mock(ObjectProvider.class);

    try (NodeRpc sourceRpc = new NodeRpc(origin, mapper);
        NodeRpc ownerRpc = new NodeRpc(owner, mapper)) {
      EnvironmentNodeRpcAssertions.registerDaemonGrantHandlers(
          ownerRpc, ownerRouteRegistry, ownerServer);

      var relayGrants =
          new RelayGrants(
              jdbc,
              lookup,
              ledger,
              sourceProvider,
              SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
              route,
              sourceRpc,
              environmentRegistry,
              mock(EnvironmentRepository.class),
              mock(NotificationBus.class),
              mock(BrowserGrants.class),
              mock(StudioAccountService.class));
      try {
        RelayGrants.Target issued =
            relayGrants.issueExec(executionId, targetEnvironmentId, operationId, "/work");
        assertNotNull(issued, "issueExec must await the remote owner grant upsert");
        assertNotNull(
            remoteGrant.get(), "the real daemon-grant.upsert RPC must reach node B first");
        assertEquals("exec", remoteGrant.get().getKey().getStreamType());
        assertEquals(operationId.toString(), remoteGrant.get().getKey().getReference());
        assertEquals(
            executionId.longValue(),
            ExecStreamGrant.parseFrom(remoteGrant.get().getParams()).getExecutionId());
        assertEquals(
            "/work", ExecStreamGrant.parseFrom(remoteGrant.get().getParams()).getWorkdir());

        try (var pair = MuxPair.open();
            var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
          relayConnections.register(targetDaemon, pair.client(), () -> true, ignored -> false);
          var targetStream =
              tasks.submit(
                  () -> {
                    var stream = pair.peer().accept();
                    stream.acknowledge(new byte[0]);
                    return stream;
                  });
          var client = new RelayNodeClient(origin);
          var admission =
              new RelayTarget.RelayAdmission(
                  targetEnvironmentId, targetInstanceId, actor, null, null);
          var hop = client.openAdmission(ownerRoute, admission);
          assertNotNull(hop);
          try (hop;
              var target = targetStream.get(5, TimeUnit.SECONDS)) {
            assertArrayEquals(new byte[0], target.parameters());
            byte[] payload = {0, 1, -1};
            hop.output().write(payload);
            assertArrayEquals(payload, target.input().readNBytes(payload.length));
            target.output().write(payload);
            assertArrayEquals(payload, hop.input().readNBytes(payload.length));
          }
        }
      } finally {
        relayGrants.close();
      }
    }
  }

  public static void exchange(
      NodeMuxConnections origin, NodeMuxConnections owner, ClusterOwnerRoute ownerRoute)
      throws Exception {
    var nodes = mock(EnvironmentOwnerRoutes.class);
    var grants = mock(RelayGrants.class);
    var connections = spy(new RelayConnections());
    var registry = mock(DaemonGrantRegistry.class);
    var ownerServer = mock(EnvironmentDaemonServer.class);
    when(ownerServer.grantRegistry()).thenReturn(registry);

    var environments = mock(EnvironmentRepository.class);
    var destination = new RelayTarget(connections, grants, null, ownerServer, environments);
    new NodeRelayIngress(owner, nodes, destination);
    var client = new RelayNodeClient(origin);
    var environment = new EnvironmentId(nextId());
    var key = RelayTypes.encodePublicKey(new byte[32]);
    var daemon = new Daemon(environment.value(), UUID.randomUUID(), UUID.randomUUID(), key);
    var sourceGrant =
        new DaemonGrantRegistry.Entry(
            environment,
            daemon.instanceId().toString(),
            new DaemonGrantRegistry.Owner(USER, UUID.randomUUID(), UUID.randomUUID()),
            Grant.newBuilder()
                .setKey(
                    GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[32])).build())
                .build());
    when(registry.find(eq(environment), eq(daemon.instanceId().toString()), any()))
        .thenAnswer(
            invocation ->
                ((Predicate<DaemonGrantRegistry.Entry>) invocation.getArgument(2)).test(sourceGrant)
                    ? Optional.of(sourceGrant)
                    : Optional.empty());
    when(grants.readyDaemon(environment.value())).thenReturn(daemon);
    Environment targetEnvironment = new Environment();
    targetEnvironment.setOwnerUserId(nextId());
    when(environments.getById(environment.value())).thenReturn(targetEnvironment);
    var admission =
        new RelayTarget.RelayAdmission(environment.value(), daemon.instanceId(), USER, null, null);

    var wrongOwner = ClusterOwnerRoute.remote(UUID.randomUUID());
    when(nodes.route(environment)).thenReturn(Optional.of(wrongOwner));
    assertNull(client.openAdmission(ownerRoute, admission));

    when(nodes.route(environment))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(ownerRoute.nodeInstanceId())));
    var changed =
        new RelayTarget.RelayAdmission(environment.value(), UUID.randomUUID(), USER, null, null);
    MuxException changedFailure =
        assertThrows(MuxException.class, () -> client.openAdmission(ownerRoute, changed));
    assertEquals(MuxException.REFUSED_STREAM, changedFailure.code());
    assertEquals("TARGET_CHANGED", changedFailure.getMessage());

    var unauthorized =
        new RelayTarget.RelayAdmission(
            environment.value(), daemon.instanceId(), nextId(), null, null);
    MuxException unauthorizedFailure =
        assertThrows(MuxException.class, () -> client.openAdmission(ownerRoute, unauthorized));
    assertEquals(MuxException.UNAUTHORIZED, unauthorizedFailure.code());

    var originRoutes = mock(EnvironmentOwnerRoutes.class);
    when(originRoutes.route(environment)).thenReturn(Optional.of(ownerRoute));
    var originTarget = mock(RelayTarget.class);
    var router = new RelayRouter(grants, connections, originRoutes, client, originTarget, null);
    exchangeThroughRouter(router, connections, daemon, false);
    exchangeThroughRouter(router, connections, daemon, true);
    verify(connections, times(2)).openRelay(any());
    verify(originRoutes, times(2)).route(environment);
    verifyNoInteractions(originTarget);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> assertTrue(((Map<?, ?>) getField(destination, "activeRelays")).isEmpty()));
  }

  private static void exchangeThroughRouter(
      RelayRouter router, RelayConnections connections, Daemon daemon, boolean cancel)
      throws Exception {
    try (var tasks = Executors.newVirtualThreadPerTaskExecutor();
        var sourcePair = MuxPair.open();
        var targetPair = MuxPair.open()) {
      Runnable unregister =
          connections.register(daemon, targetPair.client(), () -> true, ignored -> false);
      try {
        var targetStream =
            tasks.submit(
                () -> {
                  var stream = targetPair.peer().accept();
                  stream.acknowledge(new byte[0]);
                  return stream;
                });
        MuxStream source =
            sourcePair
                .peer()
                .open(
                    "relay",
                    1,
                    RelayOpen.newBuilder()
                        .setEnvironmentId(daemon.environmentId())
                        .setDaemonInstanceId(daemon.instanceId().toString())
                        .build()
                        .toByteArray());
        MuxStream incoming = sourcePair.client().accept();
        var serving =
            tasks.submit(
                () ->
                    router.serve(new BrowserSource(USER, UUID.randomUUID()), incoming, () -> true));
        assertArrayEquals(new byte[0], source.awaitAcknowledgment());
        var target = targetStream.get(5, TimeUnit.SECONDS);
        assertArrayEquals(new byte[0], target.parameters());

        byte[] request = {0, 1, -1};
        source.output().write(request);
        if (cancel) {
          assertArrayEquals(request, target.input().readNBytes(request.length));
          target.close();
          assertEquals(
              MuxException.CANCEL, assertThrows(MuxException.class, source.input()::read).code());
        } else {
          source.output().close();
          assertArrayEquals(request, target.input().readAllBytes());
          byte[] tail = {-1, 2, 0};
          target.output().write(tail);
          target.output().close();
          assertArrayEquals(tail, source.input().readAllBytes());
        }
        serving.get(5, TimeUnit.SECONDS);
      } finally {
        unregister.run();
      }
    }
  }

  private static JdbcClient jdbcFor(Map<Long, Daemon> daemons) {
    JdbcClient jdbc = mock(JdbcClient.class);
    when(jdbc.sql(any(String.class)))
        .thenAnswer(
            ignored -> {
              JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
              when(statement.param(eq("id"), any()))
                  .thenAnswer(
                      parameter -> {
                        Long environment = parameter.getArgument(1);
                        JdbcClient.StatementSpec bound = mock(JdbcClient.StatementSpec.class);
                        JdbcClient.MappedQuerySpec<Daemon> query =
                            mock(JdbcClient.MappedQuerySpec.class);
                        when(bound.query(any(RowMapper.class))).thenReturn(query);
                        when(query.optional())
                            .thenReturn(Optional.ofNullable(daemons.get(environment)));
                        return bound;
                      });
              return statement;
            });
    return jdbc;
  }

  private static Daemon daemon(Long environment, UUID instance, UUID generation) {
    return new Daemon(environment, instance, generation, RelayTypes.encodePublicKey(new byte[32]));
  }
}
