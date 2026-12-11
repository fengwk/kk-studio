package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.web.daemon.RelayRouterTest.MuxPair;

import java.net.URI;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Exercises target-owner relay admission and byte transport over the cluster's real WSS carrier.
 */
public final class NodeRelayWssAssertions {
  private static final UUID USER = UUID.randomUUID();

  private NodeRelayWssAssertions() {}

  public static void exchange(
      NodeMuxConnections origin, NodeMuxConnections owner, ClusterOwnerRoute ownerRoute)
      throws Exception {
    var nodes = mock(ClusterNodeRegistry.class);
    var grants = mock(RelayGrants.class);
    var connections = new RelayConnections();
    var registry = mock(DaemonGrantRegistry.class);
    var ownerServer = mock(EnvironmentDaemonServer.class);
    when(ownerServer.grantRegistry()).thenReturn(registry);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> ownerProvider = mock(ObjectProvider.class);
    when(ownerProvider.getIfAvailable()).thenReturn(ownerServer);
    var environments = mock(EnvironmentRepository.class);
    var destination = new RelayTarget(connections, grants, null, ownerProvider, environments);
    new NodeRelayIngress(owner, nodes, destination);
    var client = new RelayNodeClient(origin);
    var environment = new EnvironmentId(UUID.randomUUID());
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
    targetEnvironment.setOwnerUserId(UUID.randomUUID());
    when(environments.getById(environment.value())).thenReturn(targetEnvironment);
    var admission =
        new RelayTarget.RelayAdmission(environment.value(), daemon.instanceId(), USER, null, null);

    var wrongOwner =
        ClusterOwnerRoute.remote(UUID.randomUUID(), URI.create("https://not-local.example"));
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
            environment.value(), daemon.instanceId(), UUID.randomUUID(), null, null);
    MuxException unauthorizedFailure =
        assertThrows(MuxException.class, () -> client.openAdmission(ownerRoute, unauthorized));
    assertEquals(MuxException.UNAUTHORIZED, unauthorizedFailure.code());

    try (var tasks = Executors.newVirtualThreadPerTaskExecutor();
        var pair = MuxPair.open()) {
      connections.register(
          daemon, pair.client(), () -> true, Set.of("relay")::contains, ignored -> false);
      var targetStream =
          tasks.submit(
              () -> {
                var stream = pair.peer().accept();
                stream.acknowledge(new byte[0]);
                return stream;
              });
      var hop = client.openAdmission(ownerRoute, admission);
      assertNotNull(hop);
      try (hop;
          var target = targetStream.get(5, TimeUnit.SECONDS)) {
        assertArrayEquals(new byte[0], target.parameters());
        byte[] bytes = {0, 1, -1};
        hop.output().write(bytes);
        assertArrayEquals(bytes, target.input().readNBytes(bytes.length));
        target.output().write(bytes);
        assertArrayEquals(bytes, hop.input().readNBytes(bytes.length));
      }
    }
  }
}
