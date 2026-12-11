package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayRtcSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.web.daemon.RelayRouterTest.MuxPair;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Exercises the production node relay on the cluster Jetty test's real WSS carriers. */
public final class NodeRelayWssAssertions {
  private NodeRelayWssAssertions() {}

  public static void exchange(
      NodeMuxConnections origin, NodeMuxConnections owner, ClusterOwnerRoute ownerRoute)
      throws Exception {
    var nodes = mock(ClusterNodeRegistry.class);
    var grants = mock(RelayGrants.class);
    var connections = new RelayConnections();
    var clock = Clock.systemUTC();
    var destination = new RelayTarget(connections, grants, null, clock);
    var settings = mock(SystemSettingsSnapshot.class);
    var system = mock(SystemSettings.class);
    var stun = List.of("stun:stun.example:3478");
    when(settings.get()).thenReturn(system);
    when(system.mux()).thenReturn(new SystemSettings.Mux(stun));
    new NodeRelayIngress(owner, nodes, destination, settings);
    var client = new RelayNodeClient(origin);
    var environment = new EnvironmentId(UUID.randomUUID());
    var key = RelayTickets.encode(new byte[32]);
    var daemon = new Daemon(environment.value(), UUID.randomUUID(), UUID.randomUUID(), key);
    var stale = new Daemon(environment.value(), daemon.instanceId(), UUID.randomUUID(), key);
    var scope =
        new ExecScope(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "/workspace",
            clock.millis() + 30_000);
    var open = new RelayNodeClient.Open(setup(daemon, key, scope), true);
    var wrongOwner =
        ClusterOwnerRoute.remote(UUID.randomUUID(), URI.create("https://not-local.example"));
    when(nodes.route(environment)).thenReturn(Optional.of(wrongOwner));
    when(grants.isCurrent(daemon)).thenReturn(true);
    assertNull(client.open(ownerRoute, open));
    verifyNoInteractions(grants);
    when(nodes.route(environment))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(ownerRoute.nodeInstanceId())));
    assertNull(client.open(ownerRoute, new RelayNodeClient.Open(setup(stale, key, scope), true)));
    verify(grants).isCurrent(stale);

    var signal = new CompletableFuture<RelayRtcSignal>();
    try (var tasks = Executors.newVirtualThreadPerTaskExecutor();
        var pair = MuxPair.open()) {
      // The target negotiated both relay operations, so only route ownership decides admission.
      connections.register(
          daemon, pair.client(), () -> true, Set.of("file", "exec")::contains, signal::complete);
      var rejected =
          tasks.submit(
              () -> {
                try (var stream = pair.peer().accept()) {
                  stream.reset(MuxException.REFUSED_STREAM, RelayNodeClient.NOT_OWNER);
                }
                return null;
              });
      assertThrows(IOException.class, () -> client.open(ownerRoute, open));
      rejected.get(5, TimeUnit.SECONDS);

      var downstream =
          tasks.submit(
              () -> {
                var stream = pair.peer().accept();
                stream.acknowledge(new byte[0]);
                return stream;
              });
      try (var hop = assertNotNullHop(client.open(ownerRoute, open));
          var target = downstream.get(5, TimeUnit.SECONDS)) {
        var json = JsonMapper.builder().build().readTree(target.parameters());
        assertEquals(
            scope.operationId().toString(), json.get("execGrant").get("operationId").asText());
        assertEquals(daemon.generation().toString(), json.get("target").get("generation").asText());
        assertEquals(stun.getFirst(), json.get("stunUrls").get(0).asText());
        var answer = new CompletableFuture<String>();
        var reverse = tasks.submit(() -> hop.input().readNBytes(3));
        hop.offer("offer-sdp", answer::complete);
        var offer = signal.get(5, TimeUnit.SECONDS);
        assertEquals(open.setup().ticketRef(), offer.getTicketRef());
        assertEquals("offer-sdp", offer.getOffer());
        var reply = offer.toBuilder().setAnswer("answer-sdp").build();
        destination.answerRtc(stale, reply);
        destination.answerRtc(daemon, reply);
        destination.answerRtc(daemon, reply.toBuilder().setAnswer("duplicate").build());
        assertEquals("answer-sdp", answer.get(5, TimeUnit.SECONDS));

        // After acceptance the relay pumps only bytes, even if the registry changes.
        when(nodes.route(environment)).thenReturn(Optional.of(wrongOwner));
        byte[] bytes = {0, 1, -1};
        hop.output().write(bytes);
        assertArrayEquals(bytes, target.input().readNBytes(bytes.length));
        target.output().write(bytes);
        assertArrayEquals(bytes, reverse.get(5, TimeUnit.SECONDS));
      }
      when(nodes.route(environment))
          .thenReturn(Optional.of(ClusterOwnerRoute.local(ownerRoute.nodeInstanceId())));
      var copy =
          new CopyScope(
              scope.executionId(),
              scope.turnId(),
              scope.operationId(),
              "read",
              "result.txt",
              daemon.environmentId(),
              UUID.randomUUID());
      var actor = UUID.randomUUID();
      var space = UUID.randomUUID();
      when(grants.allowCopy(copy, actor, space, daemon)).thenReturn(true);
      var file =
          new RelayTarget.Open(
              key,
              key,
              daemon,
              Operation.FILE,
              scope.startBefore(),
              actor,
              space,
              null,
              null,
              copy);
      var codec = JsonMapper.builder().build();
      var fileTarget =
          tasks.submit(
              () -> {
                var stream = pair.peer().accept();
                stream.acknowledge(new byte[0]);
                return stream;
              });
      try (var hop = client.open(ownerRoute, daemon, codec.writeValueAsBytes(file));
          var target = fileTarget.get(5, TimeUnit.SECONDS)) {
        assertNotNull(hop);
        var grant = codec.readTree(target.parameters()).get("copyGrant");
        assertEquals(copy.operationId().toString(), grant.get("operationId").asText());
        assertEquals(copy.path(), grant.get("path").asText());
        assertEquals(copy.mode(), grant.get("mode").asText());
        byte[] bytes = {0, 1, -1};
        hop.output().write(bytes);
        assertArrayEquals(bytes, target.input().readNBytes(bytes.length));
      }
      verify(grants).allowCopy(copy, actor, space, daemon);
    }
  }

  private static RelayTarget.Open setup(Daemon target, String key, ExecScope scope) {
    return new RelayTarget.Open(
        key, key, target, Operation.EXEC, scope.startBefore(), null, null, null, scope, null);
  }

  private static RelayNodeClient.Hop assertNotNullHop(RelayNodeClient.Hop hop) {
    assertNotNull(hop);
    return hop;
  }
}
