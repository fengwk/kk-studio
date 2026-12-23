package fun.fengwk.kkstudio.ide.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRpc;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Confirms admission uses one target-node RPC and is never retried after an ambiguous transport
 * failure.
 */
class IdeNodeRpcClientTest {

  private static final UUID LOCAL_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID EVENT_NODE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID CONNECTION = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  private static final UUID USER = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
  private static final UUID SESSION = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
  private static final UUID LOGIN_SESSION = UUID.fromString("99999999-9999-4999-8999-999999999999");
  private static final UUID VIEW = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
  private static final UUID CLAIM = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID DAEMON = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final EnvironmentId ENVIRONMENT =
      EnvironmentId.parse("33333333-3333-3333-3333-333333333333");

  @Test
  void ambiguousAdmissionFailureIsReportedWithoutRetry() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    when(nodes.liveInternalOrigin(EVENT_NODE)).thenReturn(Optional.of(URI.create("http://node")));
    IdeBrowserUseClient client =
        new IdeBrowserUseClient(rpc, nodes, mock(IdeBrowserUseRegistry.class), LOCAL_NODE);
    IdeOpenAdmission.Request request =
        new IdeOpenAdmission.Request(
            new ConnectionIdentity(EVENT_NODE, CONNECTION),
            USER,
            SESSION,
            ENVIRONMENT,
            VIEW,
            CLAIM,
            1,
            new IdeOpenIntent.Create(null),
            DAEMON);
    IOException transportFailure = new IOException("connection lost");
    when(rpc.call(
            EVENT_NODE,
            IdeBrowserUseRpc.CLAIM_OPEN_INTENT,
            request,
            IdeBrowserUseClient.DEFAULT_REQUEST_TIMEOUT))
        .thenThrow(transportFailure);

    DomainException failure =
        assertThrows(DomainException.class, () -> client.claimOpenIntent(request));

    assertEquals("unavailable", failure.code().code());
    verify(nodes, times(1)).liveInternalOrigin(EVENT_NODE);
    verify(rpc, times(1))
        .call(
            EVENT_NODE,
            IdeBrowserUseRpc.CLAIM_OPEN_INTENT,
            request,
            IdeBrowserUseClient.DEFAULT_REQUEST_TIMEOUT);
  }

  @Test
  void proofQueriesShareAuthenticatedReplyAndCheckRequestedUser() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    when(nodes.liveInternalOrigin(EVENT_NODE)).thenReturn(Optional.of(URI.create("http://node")));
    IdeBrowserUseClient client =
        new IdeBrowserUseClient(rpc, nodes, mock(IdeBrowserUseRegistry.class), LOCAL_NODE);
    ConnectionIdentity identity = new ConnectionIdentity(EVENT_NODE, CONNECTION);
    IdeBrowserUse usage = new IdeBrowserUse(SESSION, 1, List.of(), "A".repeat(43), LOGIN_SESSION);
    IdeBrowserUseRpc.ProofQuery query = new IdeBrowserUseRpc.ProofQuery(identity, SESSION);
    IdeBrowserUseRpc.ProofReply reply =
        new IdeBrowserUseRpc.ProofReply(true, identity, SESSION, USER, usage);
    when(rpc.call(
            EVENT_NODE,
            IdeBrowserUseRpc.ACTIVE_BOUND_PROOFS,
            query,
            IdeBrowserUseClient.DEFAULT_REQUEST_TIMEOUT))
        .thenReturn(reply);

    assertEquals(usage, client.activeBoundProofs(identity, SESSION, USER).orElseThrow());
    assertEquals(
        new IdeBrowserUseClient.AuthenticatedBrowserUse(USER, usage),
        client.authenticatedBoundProofs(identity, SESSION).orElseThrow());
    verify(rpc, times(2))
        .call(
            EVENT_NODE,
            IdeBrowserUseRpc.ACTIVE_BOUND_PROOFS,
            query,
            IdeBrowserUseClient.DEFAULT_REQUEST_TIMEOUT);

    DomainException mismatch =
        assertThrows(
            DomainException.class,
            () -> client.activeBoundProofs(identity, SESSION, UUID.randomUUID()));
    assertEquals("IDE_UNAVAILABLE", mismatch.reason());
  }

  @Test
  void remotePresentUsageWithoutLoginSessionIsUnavailable() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    when(nodes.liveInternalOrigin(EVENT_NODE)).thenReturn(Optional.of(URI.create("http://node")));
    IdeBrowserUseClient client =
        new IdeBrowserUseClient(rpc, nodes, mock(IdeBrowserUseRegistry.class), LOCAL_NODE);
    ConnectionIdentity identity = new ConnectionIdentity(EVENT_NODE, CONNECTION);
    IdeBrowserUse usage = new IdeBrowserUse(SESSION, 1, List.of(), "A".repeat(43));
    IdeBrowserUseRpc.ProofQuery query = new IdeBrowserUseRpc.ProofQuery(identity, SESSION);
    when(rpc.call(
            EVENT_NODE,
            IdeBrowserUseRpc.ACTIVE_BOUND_PROOFS,
            query,
            IdeBrowserUseClient.DEFAULT_REQUEST_TIMEOUT))
        .thenReturn(new IdeBrowserUseRpc.ProofReply(true, identity, SESSION, USER, usage));

    DomainException failure =
        assertThrows(
            DomainException.class, () -> client.authenticatedBoundProofs(identity, SESSION));

    assertEquals("IDE_UNAVAILABLE", failure.reason());
  }

  @Test
  void intentAndCookieQueriesRequireAuthenticatedUser() {
    NodeRpc rpc = mock(NodeRpc.class);
    IdeBrowserUseClient client =
        new IdeBrowserUseClient(
            rpc, mock(ClusterNodeRegistry.class), mock(IdeBrowserUseRegistry.class), LOCAL_NODE);

    assertThrows(
        NullPointerException.class,
        () ->
            client.findExactIntent(
                new ConnectionIdentity(EVENT_NODE, CONNECTION),
                SESSION,
                ENVIRONMENT,
                VIEW,
                CLAIM,
                null));
    assertThrows(
        NullPointerException.class,
        () ->
            client.activeBoundProofs(
                new ConnectionIdentity(EVENT_NODE, CONNECTION), SESSION, null));
    verifyNoInteractions(rpc);
  }
}
