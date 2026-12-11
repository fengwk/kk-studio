package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.cluster.DaemonCapabilityRpc;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class DaemonCapabilityRpcHandlerTest {

  private static final UUID ENVIRONMENT = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID INSTANCE = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID GENERATION = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final Daemon DAEMON =
      new Daemon(ENVIRONMENT, INSTANCE, GENERATION, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");

  @Test
  void answersFromTheExactCurrentDaemonSession() throws Exception {
    NodeRpc nodeRpc = mock(NodeRpc.class);
    RelayConnections relayConnections = mock(RelayConnections.class);
    when(relayConnections.supports(DAEMON, "file")).thenReturn(true);
    AtomicReference<NodeRpc.Handler<DaemonCapabilityRpc.Request, DaemonCapabilityRpc.Response>>
        registered = new AtomicReference<>();
    doAnswer(
            invocation -> {
              registered.set(invocation.getArgument(1));
              return null;
            })
        .when(nodeRpc)
        .register(eq(DaemonCapabilityRpc.SUPPORTS), any());

    new DaemonCapabilityRpcHandler(nodeRpc, relayConnections);

    DaemonCapabilityRpc.Response response =
        registered
            .get()
            .handle(
                UUID.fromString("44444444-4444-4444-4444-444444444444"),
                new DaemonCapabilityRpc.Request(DAEMON, "file"));

    assertTrue(response.supported());
    verify(relayConnections).supports(DAEMON, "file");
  }
}
