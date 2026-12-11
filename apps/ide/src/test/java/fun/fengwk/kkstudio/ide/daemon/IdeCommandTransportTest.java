package fun.fengwk.kkstudio.ide.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonIdeCall;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

class IdeCommandTransportTest {

  /** 命令句柄和 Daemon 代际跨边界保持不变。 */
  @Test
  void delegatesCommandAndAbandon() {
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    IdeCommandTransport transport = new IdeCommandTransport(server);
    EnvironmentId environment = EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
    DaemonConnectionIdentity identity = new DaemonConnectionIdentity(environment, "daemon");
    UUID invocation = UUID.randomUUID();
    IdeCommand command = IdeCommand.newBuilder().build();
    CompletableFuture<IdeResult> reply = new CompletableFuture<>();
    when(server.requestIde(environment, command))
        .thenReturn(new DaemonIdeCall(identity, invocation, reply));

    IdeRequest request = transport.requestIde(environment, command);
    assertEquals(identity, request.identity());
    assertEquals(invocation, request.invocationId());
    assertSame(reply, request.reply());

    transport.abandonIde(invocation);
    verify(server).abandonIde(invocation);
  }
}
