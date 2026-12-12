package fun.fengwk.kkstudio.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseView;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.util.List;
import java.util.UUID;

/** 意图：生产 gateway 只把 typed client 结果映射为窄证明，缺失为空、失败不可用，未绑定意图不产生续租证明。 */
class IdeBrowserUseAccessTest {

  private static final UUID LOCAL_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID CONNECTION = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  private static final UUID USER = UUID.fromString("88888888-8888-8888-8888-888888888888");
  private static final UUID LOGIN_SESSION = UUID.fromString("99999999-9999-4999-8999-999999999999");
  private static final UUID DOCUMENT = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final EnvironmentId ENV =
      EnvironmentId.parse("22222222-2222-2222-2222-222222222222");
  private static final UUID VIEW = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID CLAIM = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID UNBOUND_VIEW = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID UNBOUND_CLAIM = UUID.fromString("66666666-6666-6666-6666-666666666666");

  private IdeBrowserUseRegistry registry;
  private NodeRpc rpc;
  private ClusterNodeRegistry nodes;
  private IdeBrowserUseAccess gateway;

  @BeforeEach
  void setUp() {
    registry = new IdeBrowserUseRegistry((environmentId, identity) -> {});
    rpc = mock(NodeRpc.class);
    nodes = mock(ClusterNodeRegistry.class);
    IdeBrowserUseClient client = new IdeBrowserUseClient(rpc, nodes, registry, LOCAL_NODE);
    gateway = new IdeBrowserUseAccess(client);
  }

  @Test
  void mapsExactIntentAndOnlyBoundProofs() {
    ConnectionIdentity identity = new ConnectionIdentity(LOCAL_NODE, CONNECTION);
    long generation = registry.register(identity, USER, LOGIN_SESSION);
    registry.accept(
        identity,
        generation,
        new IdeBrowserUse(
            DOCUMENT,
            4L,
            List.of(
                new IdeBrowserUseView(ENV, VIEW, CLAIM, 7L),
                new IdeBrowserUseView(
                    ENV, UNBOUND_VIEW, UNBOUND_CLAIM, null, new IdeOpenIntent.Create(null))),
            "A".repeat(43)));

    assertTrue(gateway.findExactIntent(LOCAL_NODE, CONNECTION, DOCUMENT, ENV, VIEW, CLAIM, USER));
    assertFalse(
        gateway.findExactIntent(
            LOCAL_NODE, CONNECTION, DOCUMENT, ENV, VIEW, CLAIM, UUID.randomUUID()));
    assertTrue(
        gateway.activeBoundProofs(LOCAL_NODE, CONNECTION, DOCUMENT, UUID.randomUUID()).isEmpty());
    IdeBrowserUseAccess.Proofs proofs =
        gateway.activeBoundProofs(LOCAL_NODE, CONNECTION, DOCUMENT, USER).orElseThrow();
    IdeBrowserUseAccess.Proofs authenticated =
        gateway.authenticatedBoundProofs(LOCAL_NODE, CONNECTION, DOCUMENT).orElseThrow();
    assertEquals(proofs, authenticated);

    assertEquals(DOCUMENT, proofs.browserSessionId());
    assertEquals(USER, proofs.userId());
    assertEquals(LOGIN_SESSION, proofs.loginSessionId());
    assertEquals(4L, proofs.revision());
    assertEquals(
        List.of(new IdeBrowserUseAccess.Proof(ENV, VIEW, DOCUMENT, USER, 7L)), proofs.views());
    verifyNoMoreInteractions(nodes);
  }

  @Test
  void proofsRequireAuthenticatedUserAndLoginSession() {
    assertThrows(
        NullPointerException.class,
        () ->
            new IdeBrowserUseAccess.Proofs(
                DOCUMENT, null, 1L, "A".repeat(43), LOGIN_SESSION, List.of()));
    assertThrows(
        NullPointerException.class,
        () -> new IdeBrowserUseAccess.Proofs(DOCUMENT, USER, 1L, "A".repeat(43), null, List.of()));
  }

  @Test
  void missingConnectionIsEmptyNotFabricatedUsage() {
    assertFalse(gateway.findExactIntent(LOCAL_NODE, CONNECTION, DOCUMENT, ENV, VIEW, CLAIM, USER));
    assertTrue(gateway.activeBoundProofs(LOCAL_NODE, CONNECTION, DOCUMENT, USER).isEmpty());
    assertTrue(gateway.authenticatedBoundProofs(LOCAL_NODE, CONNECTION, DOCUMENT).isEmpty());
  }
}
