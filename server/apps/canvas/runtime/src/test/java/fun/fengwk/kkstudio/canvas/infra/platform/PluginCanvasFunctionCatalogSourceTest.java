package fun.fengwk.kkstudio.canvas.infra.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** {@link PluginCanvasFunctionCatalogSource} 钉住当前快照，并只取回定义完全一致的函数。 */
class PluginCanvasFunctionCatalogSourceTest {

  private static final CanvasFunctionDefinition DEFINITION = definition("Render");
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");

  private final PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);
  private final PluginCatalogRuntime.Lease snapshotLease = mock(PluginCatalogRuntime.Lease.class);
  private CanvasFunctionCatalog catalog;

  @BeforeEach
  void setUp() {
    CanvasFunctionAdapter adapter = adapter(DEFINITION);
    PluginCatalogSnapshot snapshot = mock(PluginCatalogSnapshot.class);
    when(snapshot.configuredPlugins()).thenReturn(List.of());
    PluginCanvasFunctionCatalog view = PluginCanvasFunctionCatalog.from(snapshot, List.of(adapter));
    catalog = view.catalog();
    when(snapshot.productCatalog(PluginCanvasFunctionCatalog.class)).thenReturn(view);
    when(snapshotLease.snapshot()).thenReturn(snapshot);
    when(runtime.acquire()).thenReturn(snapshotLease);
    when(runtime.acquire(OWNER_USER_ID)).thenReturn(snapshotLease);
  }

  /** 租用钉住当前目录，require 按同一定义取回注册项。 */
  @Test
  void requiresTheCurrentDefinition() {
    try (PluginCanvasFunctionCatalogSource.Lease lease =
        new PluginCanvasFunctionCatalogSource(runtime).acquire(OWNER_USER_ID, null)) {
      assertSame(catalog, lease.catalog());
      CanvasFunctionBinding binding = new CanvasFunctionBinding(DEFINITION);
      assertSame(catalog.find("test.render").orElseThrow(), lease.require(binding));
    }
  }

  /** 函数已移除或定义变化时拒绝，绝不退回当前同名函数。 */
  @Test
  void rejectsRemovedOrChangedFunctions() {
    try (PluginCanvasFunctionCatalogSource.Lease lease =
        new PluginCanvasFunctionCatalogSource(runtime).acquire(OWNER_USER_ID, null)) {
      assertThrows(
          IllegalStateException.class,
          () -> lease.require(new CanvasFunctionBinding(definition("Changed"))));
      assertThrows(
          IllegalStateException.class,
          () ->
              lease.require(
                  new CanvasFunctionBinding(
                      CanvasFunctionDefinition.of(
                          "test.removed",
                          "Removed",
                          DEFINITION.argsSchema(),
                          CanvasResourceKind.IMAGE,
                          DEFINITION.referencePolicy()))));
    }
  }

  /** Actor 必须存在，即使内置函数只需要宿主目录，也不能静默租用。 */
  @Test
  void rejectsMissingActorInsteadOfUsingHostCatalog() {
    assertThrows(
        NullPointerException.class,
        () -> new PluginCanvasFunctionCatalogSource(runtime).acquire(null, null));

    verifyNoInteractions(runtime);
  }

  /** 内置函数使用 Actor 校验后的宿主目录租约，绑定不带插件归属。 */
  @Test
  void acquiresAndBindsBuiltInFunctionForActor() {
    try (PluginCanvasFunctionCatalogSource.Lease lease =
        new PluginCanvasFunctionCatalogSource(runtime).acquire(OWNER_USER_ID, null)) {
      CanvasFunctionCatalog.RegisteredFunction registered =
          lease.catalog().find(DEFINITION.name()).orElseThrow();

      assertEquals(new CanvasFunctionBinding(DEFINITION), lease.bind(registered));
    }

    verify(runtime).acquire();
    verifyNoMoreInteractions(runtime);
    verify(snapshotLease).close();
  }

  /** 用户目录租用必须把同一 owner UUID 传给插件宿主。 */
  @Test
  void acquiresTheCatalogForTheRequestedOwner() {
    new PluginCanvasFunctionCatalogSource(runtime).acquire(OWNER_USER_ID).close();

    verify(runtime).acquire(OWNER_USER_ID);
    verify(snapshotLease).close();
  }

  /** 缺少调用者身份时拒绝租用，不降级为宿主目录。 */
  @Test
  void rejectsMissingOwnerInsteadOfUsingHostCatalog() {
    assertThrows(
        NullPointerException.class,
        () -> new PluginCanvasFunctionCatalogSource(runtime).acquire(null));

    verifyNoInteractions(runtime);
  }

  /** 关闭幂等且只释放一次快照租用；关闭后拒绝继续使用。 */
  @Test
  void closeReleasesTheSnapshotOnce() {
    PluginCanvasFunctionCatalogSource.Lease lease =
        new PluginCanvasFunctionCatalogSource(runtime).acquire(OWNER_USER_ID, null);
    lease.close();
    lease.close();

    verify(snapshotLease, times(1)).close();
    assertThrows(IllegalStateException.class, lease::catalog);
  }

  private static CanvasFunctionAdapter adapter(CanvasFunctionDefinition definition) {
    CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
    when(adapter.functions()).thenReturn(List.of(definition));
    when(adapter.enabled()).thenReturn(true);
    return adapter;
  }

  private static CanvasFunctionDefinition definition(String description) {
    return CanvasFunctionDefinition.of(
        "test.render",
        description,
        CanvasJson.parseObject(
            "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}"),
        CanvasResourceKind.IMAGE,
        new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 1, Map.of()));
  }
}
