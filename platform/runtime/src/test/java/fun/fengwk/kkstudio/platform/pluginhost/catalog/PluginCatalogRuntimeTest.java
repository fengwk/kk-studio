package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** PluginCatalogRuntime 的用户隔离、缓存边界与实例退役契约。 */
class PluginCatalogRuntimeTest {

  private static final String PLUGIN_ID = "alpha.plugin";
  private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(5);
  private static final Instant INITIAL_TIME = Instant.parse("2025-01-01T00:00:00Z");

  /** 平台不解释的产品贡献，仅用于校验租用快照中的插件实例视图。 */
  private record FakeAdapter(String functionName) {}

  private record FakeProductCatalog(List<String> functionNames) {
    private FakeProductCatalog {
      functionNames = List.copyOf(functionNames);
    }
  }

  private final PluginConfigurationRepository repository =
      mock(PluginConfigurationRepository.class);
  private final Map<ConfigKey, PluginConfigurationRow> configurations = new HashMap<>();
  private final List<UUID> contextOwners = new ArrayList<>();
  private final MutableClock clock = new MutableClock(INITIAL_TIME);
  private final AtomicBoolean productCatalogRejects = new AtomicBoolean();

  private TestPlugin plugin;
  private PluginCatalogRuntime runtime;

  @AfterEach
  void tearDown() {
    runtime.close();
  }

  @BeforeEach
  void setUp() {
    plugin = new TestPlugin(PLUGIN_ID);
    configureRepository();
    runtime = runtime(List.of(plugin), 4);
  }

  /** 启动和宿主目录租用不读取任何用户配置，也不创建插件实例。 */
  @Test
  void constructionAndHostAcquireDoNotReadPluginConfigurations() {
    try (PluginCatalogRuntime.Lease lease = runtime.acquire()) {
      assertEquals(List.of(), lease.snapshot().configuredPlugins());
      assertEquals(
          List.of(), lease.snapshot().productCatalog(FakeProductCatalog.class).functionNames());
    }

    verifyNoInteractions(repository);
    assertEquals(0, plugin.instances.size());
  }

  /** 同一配置修订在不同 owner 下仍产生独立实例和各自的 credential context。 */
  @Test
  void sameConfigurationRevisionIsCachedIndependentlyForEachOwner() {
    UUID firstOwner = UUID.randomUUID();
    UUID secondOwner = UUID.randomUUID();
    stored(firstOwner, PLUGIN_ID, 7L);
    stored(secondOwner, PLUGIN_ID, 7L);

    try (PluginCatalogRuntime.Lease first = runtime.acquire(firstOwner, PLUGIN_ID);
        PluginCatalogRuntime.Lease second = runtime.acquire(secondOwner, PLUGIN_ID)) {
      assertNotSame(first.snapshot(), second.snapshot());
      assertEquals(Map.of(PLUGIN_ID, 7L), first.snapshot().revisions());
      assertEquals(Map.of(PLUGIN_ID, 7L), second.snapshot().revisions());
      assertEquals(List.of(firstOwner, secondOwner), contextOwners);
      assertEquals(2, plugin.instances.size());
    }
  }

  /** 聚合租用为指定 owner 装配全部已安装插件，且目录只包含该 owner 的实例。 */
  @Test
  void aggregateAcquireBuildsAnOwnersInstalledPluginCatalog() {
    UUID owner = UUID.randomUUID();
    TestPlugin secondPlugin = new TestPlugin("beta.plugin");
    runtime.close();
    runtime = runtime(List.of(plugin, secondPlugin), 4);
    stored(owner, PLUGIN_ID, 3L);
    stored(owner, "beta.plugin", 3L);

    try (PluginCatalogRuntime.Lease lease = runtime.acquire(owner)) {
      assertEquals(
          List.of(PLUGIN_ID, "beta.plugin"),
          lease.snapshot().configuredPlugins().stream()
              .map(configured -> configured.descriptor().pluginId())
              .toList());
      assertEquals(
          List.of("product.run", "product.run"),
          lease.snapshot().productCatalog(FakeProductCatalog.class).functionNames());
      assertEquals(List.of(owner, owner), contextOwners);
      assertEquals(1, plugin.instances.size());
      assertEquals(1, secondPlugin.instances.size());
    }
  }

  /** 定向租用仅装配所请求的插件，不会构造其他已安装插件的上下文。 */
  @Test
  void targetedAcquireDoesNotConfigureOtherInstalledPlugins() {
    UUID owner = UUID.randomUUID();
    TestPlugin secondPlugin = new TestPlugin("beta.plugin");
    runtime.close();
    runtime = runtime(List.of(plugin, secondPlugin), 4);
    stored(owner, PLUGIN_ID, 1L);
    stored(owner, "beta.plugin", 1L);

    try (PluginCatalogRuntime.Lease lease = runtime.acquire(owner, PLUGIN_ID)) {
      assertEquals(
          List.of(PLUGIN_ID),
          lease.snapshot().configuredPlugins().stream()
              .map(configured -> configured.descriptor().pluginId())
              .toList());
      assertThrows(IllegalStateException.class, lease.snapshot()::harnessCatalog);
      assertThrows(IllegalStateException.class, lease.snapshot()::providers);
      assertEquals(List.of(owner), contextOwners);
      assertEquals(0, secondPlugin.instances.size());
    }
  }

  /** 配置修订变化会退役旧实例，但旧租用仍可用到释放；退役实例仍计入缓存上限。 */
  @Test
  void inFlightGenerationRetirementCountsAgainstStrictCacheBound() {
    runtime.close();
    runtime = runtime(List.of(plugin), 1);
    UUID owner = UUID.randomUUID();
    stored(owner, PLUGIN_ID, 1L);
    PluginCatalogRuntime.Lease oldLease = runtime.acquire(owner, PLUGIN_ID);
    PluginCatalogSnapshot oldSnapshot = oldLease.snapshot();

    stored(owner, PLUGIN_ID, 2L);
    DomainException full =
        assertThrows(DomainException.class, () -> runtime.acquire(owner, PLUGIN_ID));

    assertEquals(DomainErrorCode.UNAVAILABLE, full.code());
    assertEquals("PLUGIN_CACHE_BUSY", full.reason());
    assertSame(oldSnapshot, oldLease.snapshot());
    assertEquals(0, plugin.instances.get(0).closeCount);

    oldLease.close();
    assertEquals(1, plugin.instances.get(0).closeCount);
    try (PluginCatalogRuntime.Lease newLease = runtime.acquire(owner, PLUGIN_ID)) {
      assertNotSame(oldSnapshot, newLease.snapshot());
      assertEquals(Map.of(PLUGIN_ID, 2L), newLease.snapshot().revisions());
    }
  }

  /** 空闲达到超时边界时被确定性回收，下次租用按当前配置重新装配。 */
  @Test
  void idleEntriesAreSweptAtTheTimeoutBoundary() {
    UUID owner = UUID.randomUUID();
    stored(owner, PLUGIN_ID, 1L);
    PluginCatalogSnapshot cached;
    try (PluginCatalogRuntime.Lease lease = runtime.acquire(owner, PLUGIN_ID)) {
      cached = lease.snapshot();
    }
    assertEquals(0, plugin.instances.get(0).closeCount);

    clock.advance(IDLE_TIMEOUT);
    runtime.reapIdle();

    assertEquals(1, plugin.instances.get(0).closeCount);
    try (PluginCatalogRuntime.Lease fresh = runtime.acquire(owner, PLUGIN_ID)) {
      assertNotSame(cached, fresh.snapshot());
      assertEquals(2, plugin.instances.size());
    }
  }

  /** 配置在实例构建期间变化时拒绝发布并回收候选实例；重试使用稳定版本成功。 */
  @Test
  void configurationChangeDuringBuildDiscardsCandidate() {
    UUID owner = UUID.randomUUID();
    stored(owner, PLUGIN_ID, 1L);
    AtomicBoolean changeDuringContextCreation = new AtomicBoolean(true);
    runtime.close();
    runtime =
        runtime(
            List.of(plugin),
            4,
            (ownerUserId, definition, config) -> {
              contextOwners.add(ownerUserId);
              if (changeDuringContextCreation.getAndSet(false)) {
                stored(ownerUserId, definition.descriptor().pluginId(), 2L);
              }
              return context();
            });

    DomainException failure =
        assertThrows(DomainException.class, () -> runtime.acquire(owner, PLUGIN_ID));

    assertEquals(DomainErrorCode.UNAVAILABLE, failure.code());
    assertEquals("PLUGIN_NOT_APPLIED", failure.reason());
    assertEquals(1, plugin.instances.size());
    assertEquals(1, plugin.instances.get(0).closeCount);
    try (PluginCatalogRuntime.Lease lease = runtime.acquire(owner, PLUGIN_ID)) {
      assertEquals(Map.of(PLUGIN_ID, 2L), lease.snapshot().revisions());
    }
  }

  /** 产品目录校验失败会回收候选实例，不影响后续同一配置的重试。 */
  @Test
  void productCatalogValidationFailureDiscardsCandidate() {
    UUID owner = UUID.randomUUID();
    stored(owner, PLUGIN_ID, 1L);
    productCatalogRejects.set(true);

    DomainException failure =
        assertThrows(DomainException.class, () -> runtime.acquire(owner, PLUGIN_ID));

    assertEquals("PLUGIN_NOT_APPLIED", failure.reason());
    assertEquals(1, plugin.instances.size());
    assertEquals(1, plugin.instances.get(0).closeCount);
    productCatalogRejects.set(false);
    try (PluginCatalogRuntime.Lease lease = runtime.acquire(owner, PLUGIN_ID)) {
      assertEquals(
          List.of("product.run"),
          lease.snapshot().productCatalog(FakeProductCatalog.class).functionNames());
    }
  }

  /** 构建校验失败回收本次候选；未知插件和关闭后的 runtime 不会授予租用。 */
  @Test
  void failedBuildUnknownPluginAndClosedRuntimeDoNotLeakInstances() {
    UUID owner = UUID.randomUUID();
    plugin.failure = new IllegalStateException("configure failed");
    DomainException failedBuild =
        assertThrows(DomainException.class, () -> runtime.acquire(owner, PLUGIN_ID));
    assertEquals("PLUGIN_NOT_APPLIED", failedBuild.reason());
    DomainException unknownPlugin =
        assertThrows(DomainException.class, () -> runtime.acquire(owner, "missing.plugin"));
    assertEquals(DomainErrorCode.NOT_FOUND, unknownPlugin.code());
    assertEquals(0, plugin.instances.size());

    plugin.failure = null;
    PluginCatalogRuntime.Lease lease = runtime.acquire(owner, PLUGIN_ID);
    runtime.close();
    assertThrows(IllegalStateException.class, runtime::acquire);
    assertEquals(0, plugin.instances.get(0).closeCount);
    lease.close();
    lease.close();
    assertEquals(1, plugin.instances.get(0).closeCount);
  }

  private void configureRepository() {
    doAnswer(
            invocation ->
                Optional.ofNullable(
                    configurations.get(
                        new ConfigKey(invocation.getArgument(0), invocation.getArgument(1)))))
        .when(repository)
        .find(any(UUID.class), anyString());
  }

  private PluginCatalogRuntime runtime(List<Plugin> plugins, int maxEntries) {
    return runtime(plugins, maxEntries, this::createContext);
  }

  private PluginCatalogRuntime runtime(
      List<Plugin> plugins, int maxEntries, PluginCatalogRuntime.Contexts pluginContexts) {
    return new PluginCatalogRuntime(
        new PluginRegistry(plugins),
        repository,
        pluginContexts,
        List.of(),
        this::productCatalog,
        maxEntries,
        IDLE_TIMEOUT,
        clock);
  }

  private PluginContext createContext(UUID ownerUserId, Plugin definition, PluginConfig config) {
    contextOwners.add(ownerUserId);
    return context();
  }

  private static PluginContext context() {
    return new PluginContext(
        mock(PluginCredentialAccess.class), Optional.empty(), Optional.empty(), Optional.empty());
  }

  private FakeProductCatalog productCatalog(PluginCatalogSnapshot snapshot) {
    if (productCatalogRejects.get()) {
      throw new IllegalArgumentException("duplicate product function name");
    }
    List<String> names = new ArrayList<>();
    for (PluginCatalogSnapshot.ConfiguredPlugin configured : snapshot.configuredPlugins()) {
      for (FakeAdapter adapter : configured.instance().contributions(FakeAdapter.class)) {
        names.add(adapter.functionName());
      }
    }
    return new FakeProductCatalog(names);
  }

  private void stored(UUID owner, String pluginId, long revision) {
    configurations.put(
        new ConfigKey(owner, pluginId),
        new PluginConfigurationRow(owner, pluginId, revision, "{}"));
  }

  private record ConfigKey(UUID ownerUserId, String pluginId) {}

  private static final class TestPlugin implements Plugin {
    private final String pluginId;
    private final List<CountingInstance> instances = new ArrayList<>();
    private RuntimeException failure;

    private TestPlugin(String pluginId) {
      this.pluginId = pluginId;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(pluginId, pluginId, "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return TestPluginFixtures.EMPTY_SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      if (failure != null) {
        throw failure;
      }
      CountingInstance instance = new CountingInstance();
      instances.add(instance);
      return instance;
    }
  }

  private static final class CountingInstance implements PluginInstance {
    private static final List<Object> CONTRIBUTIONS = List.of(new FakeAdapter("product.run"));
    private int closeCount;

    @Override
    public <T> List<T> contributions(Class<T> type) {
      return PluginInstance.contributionsOf(type, CONTRIBUTIONS);
    }

    @Override
    public void close() {
      closeCount++;
    }
  }

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    private MutableClock(Instant initial) {
      current = new AtomicReference<>(initial);
    }

    private void advance(Duration duration) {
      current.updateAndGet(instant -> instant.plus(duration));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current.get();
    }
  }
}
