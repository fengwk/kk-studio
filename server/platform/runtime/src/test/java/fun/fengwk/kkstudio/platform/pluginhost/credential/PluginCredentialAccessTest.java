package fun.fengwk.kkstudio.platform.pluginhost.credential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;

import java.util.UUID;

/** 单 Plugin 访问视图：作用域视图只读写自己的凭据，候选视图绝不触碰真实凭据。 */
class PluginCredentialAccessTest {

  private static final UUID OWNER_USER_ID = UUID.randomUUID();
  private static final UUID GENERATION = UUID.randomUUID();
  private static final PluginCredentialSnapshot SNAPSHOT =
      new PluginCredentialSnapshot(
          GENERATION, "alpha", PluginCredentialKind.STATIC_KEY, null, null, 1L, "{\"key\":\"k\"}");

  private final PluginCredentialStore store = mock(PluginCredentialStore.class);

  /** 作用域视图按自己的 pluginId 读取并委托拒绝。 */
  @Test
  void scopedAccessDelegatesForItsOwnPlugin() {
    ScopedPluginCredentialAccess access =
        new ScopedPluginCredentialAccess(OWNER_USER_ID, "alpha", GENERATION, store, () -> SNAPSHOT);
    when(store.rejectUsed(OWNER_USER_ID, SNAPSHOT, "bad")).thenReturn(true);

    assertSame(SNAPSHOT, access.resolve());
    assertTrue(access.rejectUsed(SNAPSHOT, "bad"));
    verify(store).rejectUsed(OWNER_USER_ID, SNAPSHOT, "bad");
  }

  /** 别的 Plugin 的快照在写入前被拒绝。 */
  @Test
  void scopedAccessRejectsAnotherPluginsSnapshot() {
    ScopedPluginCredentialAccess access =
        new ScopedPluginCredentialAccess(OWNER_USER_ID, "beta", GENERATION, store, () -> SNAPSHOT);

    assertThrows(IllegalArgumentException.class, () -> access.rejectUsed(SNAPSHOT, "bad"));
    verifyNoInteractions(store);
  }

  /** 作用域快照代际固定；同一 Plugin 的旧代快照也不能触发拒绝写入。 */
  @Test
  void scopedAccessRejectsAnotherGeneration() {
    ScopedPluginCredentialAccess access =
        new ScopedPluginCredentialAccess(OWNER_USER_ID, "alpha", GENERATION, store, () -> SNAPSHOT);
    PluginCredentialSnapshot oldGeneration =
        new PluginCredentialSnapshot(
            UUID.randomUUID(), "alpha", PluginCredentialKind.STATIC_KEY, null, null, 1L, "{}");

    assertThrows(IllegalArgumentException.class, () -> access.rejectUsed(oldGeneration, "bad"));
    verifyNoInteractions(store);
  }

  /** 候选视图返回将要写入的凭据；没有候选凭据时以 NOT_CONNECTED 拒绝，拒绝调用恒为 no-op。 */
  @Test
  void fixedAccessExposesOnlyTheCandidate() {
    assertSame(SNAPSHOT, new FixedPluginCredentialAccess(SNAPSHOT).resolve());
    assertFalse(new FixedPluginCredentialAccess(SNAPSHOT).rejectUsed(SNAPSHOT, "bad"));

    PluginCredentialUnavailableException error =
        assertThrows(
            PluginCredentialUnavailableException.class,
            () -> new FixedPluginCredentialAccess(null).resolve());
    assertEquals(PluginCredentialUnavailableReason.NOT_CONNECTED, error.reason());
  }
}
