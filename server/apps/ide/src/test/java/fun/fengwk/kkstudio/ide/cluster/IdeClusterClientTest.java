package fun.fengwk.kkstudio.ide.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.UUID;

class IdeClusterClientTest {
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final String VIEW = "22222222-2222-4222-8222-222222222222";
  private static final ClusterOwnerRoute OWNER =
      ClusterOwnerRoute.remote(UUID.fromString("33333333-3333-4333-8333-333333333333"));
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(UUID.fromString("44444444-4444-4444-8444-444444444444"), StudioRole.USER);
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  private final NodeRpc rpc = mock(NodeRpc.class);
  private final IdeClusterClient client = new IdeClusterClient(rpc);

  @ParameterizedTest
  @CsvSource({
    "false, false, IDE_UNAVAILABLE",
    "false, true, IDE_OUTCOME_UNKNOWN",
    "true, true, IDE_OUTCOME_UNKNOWN"
  })
  void closeTimeoutDependsOnRpcAdmissionNotDiscard(boolean discard, boolean admitted, String reason)
      throws Exception {
    var close = new EnvironmentIdeCloseViewDTO();
    close.setDiscard(discard);
    var request = new IdeNodeRpc.CloseView(ENV.value(), VIEW, close, PRINCIPAL);
    when(rpc.call(OWNER.nodeInstanceId(), IdeNodeRpc.CLOSE_VIEW, request, TIMEOUT))
        .thenThrow(new NodeRpc.Unavailable(admitted, new SocketTimeoutException()));

    var failure =
        assertThrows(
            DomainException.class, () -> client.closeView(ENV, OWNER, VIEW, close, PRINCIPAL));

    assertEquals(reason, failure.reason());
    verify(rpc).call(OWNER.nodeInstanceId(), IdeNodeRpc.CLOSE_VIEW, request, TIMEOUT);
  }

  @Test
  void admittedReadTimeoutDoesNotReportAnUncertainMutation() throws Exception {
    var request = new IdeNodeRpc.ListWindows(ENV.value(), PRINCIPAL.userId());
    when(rpc.call(OWNER.nodeInstanceId(), IdeNodeRpc.LIST_WINDOWS, request, TIMEOUT))
        .thenThrow(new NodeRpc.Unavailable(true, new SocketTimeoutException()));

    var failure =
        assertThrows(DomainException.class, () -> client.listManagedWindows(ENV, OWNER, PRINCIPAL));

    assertEquals("IDE_UNAVAILABLE", failure.reason());
  }

  @Test
  void remoteCloseKeepsTheOwnerHiddenResourceReason() throws Exception {
    var close = new EnvironmentIdeCloseViewDTO();
    var request = new IdeNodeRpc.CloseView(ENV.value(), VIEW, close, PRINCIPAL);
    when(rpc.call(OWNER.nodeInstanceId(), IdeNodeRpc.CLOSE_VIEW, request, TIMEOUT))
        .thenThrow(
            new NodeRpc.Failure("domain:NOT_FOUND:RESOURCE_NOT_FOUND:", "Resource not found"));

    var failure =
        assertThrows(
            DomainException.class, () -> client.closeView(ENV, OWNER, VIEW, close, PRINCIPAL));

    assertEquals(DomainErrorCode.NOT_FOUND, failure.code());
    assertEquals("RESOURCE_NOT_FOUND", failure.reason());
  }
}
