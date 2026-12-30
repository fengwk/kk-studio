package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginCapability;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.lang.reflect.Field;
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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/** PluginCatalogRuntime 的用户隔离、缓存边界与实例退役契约。 */
class PluginCatalogRuntimeTest {
  private final AtomicLong ids = new AtomicLong(700);

  private static final String PLUGIN_ID = "alpha.plugin";
  private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(5);
  private static final Instant INITIAL_TIME = Instant.parse("2025-01-01T00:00:00Z");

  private final PluginConfigurationRepository repository =
      mock(PluginConfigurationRepository.class);
  private final Map<ConfigKey, PluginConfigurationRow> configurations = new HashMap<>();
  private final List<Long> contextOwners = new ArrayList<>();
  private final MutableClock clock = new MutableClock(INITIAL_TIME);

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

  /** 启动不读取任何用户配置，也不创建插件实例。 */
  @Test
  void constructionDoesNotReadPluginConfigurations() {
    verifyNoInteractions(repository);
    assertEquals(0, plugin.instances.size());
  }

  /** 同一配置修订在不同 owner 下仍产生独立实例和各自的 credential context。 */
  @Test
  void sameConfigurationRevisionIsCachedIndependentlyForEachOwner() {
    Long firstOwner = ids.incrementAndGet();
    Long secondOwner = ids.incrementAndGet();
    stored(firstOwner, PLUGIN_ID, 7L);
    stored(secondOwner, PLUGIN_ID, 7L);

    try (PluginCatalogRuntime.Lease first = runtime.acquire(firstOwner, PLUGIN_ID);
        PluginCatalogRuntime.Lease second = runtime.acquire(secondOwner, PLUGIN_ID)) {
      assertNotSame(first.snapshot(), second.snapshot());
      assertEquals(
          Map.of(PLUGIN_ID, 7L),
          first.snapshot().configuredPlugins().stream()
              .collect(
                  Collectors.toMap(
                      configured -> configured.descriptor().pluginId(),
                      configured -> configured.config().revision())));
      assertEquals(
          Map.of(PLUGIN_ID, 7L),
          second.snapshot().configuredPlugins().stream()
              .collect(
                  Collectors.toMap(
                      configured -> configured.descriptor().pluginId(),
                      configured -> configured.config().revision())));
      assertEquals(List.of(firstOwner, secondOwner), contextOwners);
      assertEquals(2, plugin.instances.size());
    }
  }

  @Test
  void sparseDefaultsCannotReachConfigureUntilRequiredValueIsStored() {
    Long owner = ids.incrementAndGet();
    plugin.schema =
        new PluginConfigSchema(
            new InputSchema(null, Map.of("mode", new StringSchema(null)), Set.of("mode"), false),
            "{}",
            Map.of());
    DomainException error =
        assertThrows(
            DomainException.class,
            () -> {
              try (var ignored = runtime.acquire(owner, PLUGIN_ID)) {}
            });
    assertEquals("PLUGIN_NOT_APPLIED", error.reason());
    assertTrue(plugin.instances.isEmpty());
    configurations.put(
        new ConfigKey(owner, PLUGIN_ID),
        new PluginConfigurationRow(PLUGIN_ID, 2L, "{\"mode\":\"a\"}"));
    try (var lease = runtime.acquire(owner, PLUGIN_ID)) {
      assertEquals(1, plugin.instances.size());
      assertSame(
          plugin.instances.getFirst(), lease.snapshot().configuredPlugins().getFirst().instance());
    }
  }

  /** 聚合租用为指定 owner 装配全部已安装插件，且目录只包含该 owner 的实例。 */
  @Test
  void aggregateAcquireBuildsAnOwnersInstalledPluginCatalog() {
    Long owner = ids.incrementAndGet();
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
      assertSame(
          plugin.instances.getFirst(), lease.snapshot().configuredPlugins().getFirst().instance());
      assertSame(
          secondPlugin.instances.getFirst(),
          lease.snapshot().configuredPlugins().getLast().instance());
      assertEquals(List.of(owner, owner), contextOwners);
      assertEquals(1, plugin.instances.size());
      assertEquals(1, secondPlugin.instances.size());
    }
  }

  /** 定向租用仅装配所请求的插件，不会构造其他已安装插件的上下文。 */
  @Test
  void targetedAcquireDoesNotConfigureOtherInstalledPlugins() {
    Long owner = ids.incrementAndGet();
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
      assertEquals(List.of(owner), contextOwners);
      assertEquals(0, secondPlugin.instances.size());
    }
  }

  /** 配置修订变化会退役旧实例，但旧租用仍可用到释放；退役实例仍计入缓存上限。 */
  @Test
  void inFlightGenerationRetirementCountsAgainstStrictCacheBound() {
    runtime.close();
    runtime = runtime(List.of(plugin), 1);
    Long owner = ids.incrementAndGet();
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
      assertEquals(
          Map.of(PLUGIN_ID, 2L),
          newLease.snapshot().configuredPlugins().stream()
              .collect(
                  Collectors.toMap(
                      configured -> configured.descriptor().pluginId(),
                      configured -> configured.config().revision())));
    }
  }

  /** 空闲达到超时边界时被确定性回收，下次租用按当前配置重新装配。 */
  @Test
  void idleEntriesAreSweptAtTheTimeoutBoundary() {
    Long owner = ids.incrementAndGet();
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
    Long owner = ids.incrementAndGet();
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
      assertEquals(
          Map.of(PLUGIN_ID, 2L),
          lease.snapshot().configuredPlugins().stream()
              .collect(
                  Collectors.toMap(
                      configured -> configured.descriptor().pluginId(),
                      configured -> configured.config().revision())));
    }
  }

  /** 读取工具失败会回收候选实例，不影响后续同一配置的重试。 */
  @Test
  void toolReadFailureDiscardsCandidate() {
    Long owner = ids.incrementAndGet();
    stored(owner, PLUGIN_ID, 1L);
    plugin.failTools = true;

    DomainException failure =
        assertThrows(DomainException.class, () -> runtime.acquire(owner, PLUGIN_ID));

    assertEquals("PLUGIN_NOT_APPLIED", failure.reason());
    assertEquals(1, plugin.instances.size());
    assertEquals(1, plugin.instances.get(0).closeCount);
    plugin.failTools = false;
    try (PluginCatalogRuntime.Lease lease = runtime.acquire(owner, PLUGIN_ID)) {
      assertSame(
          plugin.instances.getLast(), lease.snapshot().configuredPlugins().getFirst().instance());
    }
  }

  /** 构建校验失败回收本次候选；未知插件和关闭后的 runtime 不会授予租用。 */
  @Test
  void failedBuildUnknownPluginAndClosedRuntimeDoNotLeakInstances() {
    Long owner = ids.incrementAndGet();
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
    assertThrows(IllegalStateException.class, () -> runtime.acquire(owner));
    assertEquals(0, plugin.instances.get(0).closeCount);
    lease.close();
    lease.close();
    assertEquals(1, plugin.instances.get(0).closeCount);
  }

  /** 一个用户的目录构建阻塞时，另一用户仍能取得目录。 */
  @Test
  void blockedBuildDoesNotDelayAnotherOwner() throws Exception {
    Long owner = ids.incrementAndGet();
    Long otherOwner = ids.incrementAndGet();
    BuildGate gate = new BuildGate();
    runtime.close();
    runtime =
        runtime(
            List.of(plugin),
            2,
            (id, definition, config) -> {
              if (id.equals(owner)) {
                gate.block();
              }
              return context();
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(
              () -> {
                try (var lease = runtime.acquire(owner)) {
                  return lease.snapshot().configuredPlugins().getFirst().instance();
                }
              });
      PluginCatalogSnapshot other;
      try {
        gate.awaitBuild();
        other = executor.submit(() -> snapshotFor(otherOwner)).get(5, TimeUnit.SECONDS);
      } finally {
        gate.resume.countDown();
      }
      assertNotSame(
          other.configuredPlugins().getFirst().instance(), first.get(5, TimeUnit.SECONDS));
    }
  }

  /** 同键并发构建复用先安装的快照，关闭多余实例，且不占用第二个缓存名额。 */
  @Test
  void concurrentSameKeyBuildsKeepOnlyTheFirstInstalledSnapshot() throws Exception {
    Long owner = ids.incrementAndGet();
    BuildGate gate = new BuildGate();
    AtomicBoolean firstBuild = new AtomicBoolean(true);
    runtime.close();
    runtime =
        runtime(
            List.of(plugin),
            1,
            (id, definition, config) -> {
              if (firstBuild.getAndSet(false)) {
                gate.block();
              }
              return context();
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var delayed = executor.submit(() -> snapshotFor(owner));
      PluginCatalogSnapshot kept;
      try {
        gate.awaitBuild();
        kept = executor.submit(() -> snapshotFor(owner)).get(5, TimeUnit.SECONDS);
      } finally {
        gate.resume.countDown();
      }
      assertSame(kept, delayed.get(5, TimeUnit.SECONDS));
      assertEquals(List.of(0, 1), plugin.instances.stream().map(it -> it.closeCount).toList());
    }
    runtime.close();
    assertEquals(List.of(1, 1), plugin.instances.stream().map(it -> it.closeCount).toList());
  }

  /** 关闭不等待正在构建的候选；完成构建后不发布候选且关闭其实例。 */
  @Test
  void closeDuringBuildDiscardsCandidate() throws Exception {
    Long owner = ids.incrementAndGet();
    BuildGate gate = new BuildGate();
    runtime.close();
    runtime =
        runtime(
            List.of(plugin),
            1,
            (id, definition, config) -> {
              gate.block();
              return context();
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var pending = executor.submit(() -> snapshotFor(owner));
      try {
        gate.awaitBuild();
        executor.submit(runtime::close).get(5, TimeUnit.SECONDS);
      } finally {
        gate.resume.countDown();
      }
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
      assertInstanceOf(IllegalStateException.class, failure.getCause());
      assertEquals(1, plugin.instances.size());
      assertEquals(1, plugin.instances.getFirst().closeCount);
      assertRuntimeEmpty(runtime);
    }
  }

  /** 同键并发获取最终共享一个快照，所有持有者释放后引用计数归零且实例只关闭一次。 */
  @Test
  void concurrentAcquireReusesOneEntryAndReleasesAllHolders() throws Exception {
    Long owner = ids.incrementAndGet();
    stored(owner, PLUGIN_ID, 1L);
    int workers = 8;
    List<PluginCatalogRuntime.Lease> leases = new ArrayList<>();
    try (var executor = Executors.newFixedThreadPool(workers)) {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<PluginCatalogRuntime.Lease>> futures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        futures.add(
            executor.submit(
                () -> {
                  assertTrue(start.await(5, TimeUnit.SECONDS), "start did not release");
                  return runtime.acquire(owner, PLUGIN_ID);
                }));
      }
      start.countDown();
      try {
        for (var future : futures) {
          leases.add(future.get(10, TimeUnit.SECONDS));
        }
        PluginCatalogSnapshot expected = leases.getFirst().snapshot();
        for (PluginCatalogRuntime.Lease lease : leases) {
          assertSame(expected, lease.snapshot());
        }
        assertCachedHolders(runtime, workers);
      } finally {
        for (PluginCatalogRuntime.Lease lease : leases) {
          lease.close();
        }
      }
    }
    assertCachedHolders(runtime, 0);
    runtime.close();
    assertRuntimeEmpty(runtime);
    assertTrue(plugin.instances.stream().allMatch(instance -> instance.closeCount == 1));
  }

  /** 构建完成后遇到更新的已安装修订，候选实例被回收且不污染缓存引用计数。 */
  @Test
  void staleRevisionConflictDuringInstallDiscardsCandidate() throws Exception {
    runtime.close();
    BuildGate gate = new BuildGate();
    AtomicBoolean blockFirstBuild = new AtomicBoolean(true);
    runtime =
        runtime(
            List.of(plugin),
            4,
            (id, definition, config) -> {
              if (blockFirstBuild.getAndSet(false)) {
                gate.block();
              }
              return context();
            });
    Long owner = ids.incrementAndGet();
    ThreadLocal<Long> revision = ThreadLocal.withInitial(() -> 1L);
    doAnswer(
            invocation ->
                Optional.of(
                    new PluginConfigurationRow(invocation.getArgument(1), revision.get(), "{}")))
        .when(repository)
        .find(any(Long.class), anyString());

    try (var executor = Executors.newFixedThreadPool(2)) {
      var stale =
          executor.submit(
              () -> {
                revision.set(1L);
                try {
                  return runtime.acquire(owner, PLUGIN_ID);
                } finally {
                  revision.remove();
                }
              });
      try {
        gate.awaitBuild();
        revision.set(2L);
        try (PluginCatalogRuntime.Lease newer = runtime.acquire(owner, PLUGIN_ID)) {
          assertEquals(2L, newer.snapshot().configuredPlugins().getFirst().config().revision());
        }
      } finally {
        gate.resume.countDown();
      }
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> stale.get(5, TimeUnit.SECONDS));
      assertInstanceOf(DomainException.class, failure.getCause());
      assertEquals("PLUGIN_NOT_APPLIED", ((DomainException) failure.getCause()).reason());
    }
    assertCachedHolders(runtime, 0);
    assertLiveEntries(runtime, 1);
    runtime.close();
    assertRuntimeEmpty(runtime);
    assertTrue(plugin.instances.stream().allMatch(instance -> instance.closeCount == 1));
  }

  /** 一个快照关闭抛 Error 时，目录关闭仍继续释放其余条目并最后抛出首个 Error。 */
  @Test
  void catalogCloseContinuesReleasingOtherSnapshotsAfterError() {
    runtime.close();
    TestPlugin throwing = new TestPlugin("throwing.plugin");
    throwing.closeFailure = new AssertionError("close failed");
    runtime = runtime(List.of(throwing, plugin), 4);
    Long throwingOwner = ids.incrementAndGet();
    Long normalOwner = ids.incrementAndGet();
    stored(throwingOwner, "throwing.plugin", 1L);
    stored(normalOwner, PLUGIN_ID, 1L);

    PluginCatalogRuntime.Lease throwingLease = runtime.acquire(throwingOwner, "throwing.plugin");
    PluginCatalogRuntime.Lease normalLease = runtime.acquire(normalOwner, PLUGIN_ID);
    throwingLease.close();
    normalLease.close();

    AssertionError error = assertThrows(AssertionError.class, runtime::close);
    assertEquals("close failed", error.getMessage());
    assertEquals(1, throwing.instances.getFirst().closeCount);
    assertEquals(1, plugin.instances.getFirst().closeCount);
    assertRuntimeEmpty(runtime);
  }

  /** 聚合租用中途失败时归还已取得的实例：它回到空闲缓存，可复用，也能按空闲时间回收。 */
  @Test
  void aggregateAcquireReturnsAlreadyAcquiredEntriesWhenALaterPluginFails() {
    Long owner = ids.incrementAndGet();
    TestPlugin failing = new TestPlugin("beta.plugin");
    failing.failure = new IllegalStateException("configure failed");
    runtime.close();
    runtime = runtime(List.of(plugin, failing), 4);

    DomainException failure = assertThrows(DomainException.class, () -> runtime.acquire(owner));

    assertEquals("PLUGIN_NOT_APPLIED", failure.reason());
    assertCachedHolders(runtime, 0);
    assertLiveEntries(runtime, 1);
    snapshotFor(owner);
    assertEquals(1, plugin.instances.size());
    clock.advance(IDLE_TIMEOUT);
    runtime.reapIdle();
    assertEquals(1, plugin.instances.getFirst().closeCount);
    assertRuntimeEmpty(runtime);
  }

  /** 缓存已满时淘汰最久未用的空闲实例，仍被租用和最近用过的实例保留。 */
  @Test
  void fullCacheEvictsTheLeastRecentlyUsedIdleEntry() {
    runtime.close();
    runtime = runtime(List.of(plugin), 3);
    Long leasedOwner = ids.incrementAndGet();
    Long staleOwner = ids.incrementAndGet();
    Long recentOwner = ids.incrementAndGet();

    try (PluginCatalogRuntime.Lease leased = runtime.acquire(leasedOwner, PLUGIN_ID)) {
      snapshotFor(staleOwner);
      PluginCatalogSnapshot recent = snapshotFor(recentOwner);
      snapshotFor(ids.incrementAndGet());

      assertEquals(
          List.of(0, 1, 0, 0), plugin.instances.stream().map(it -> it.closeCount).toList());
      assertLiveEntries(runtime, 3);
      assertSame(recent, snapshotFor(recentOwner));
      assertSame(leased.snapshot(), snapshotFor(leasedOwner));
    }
  }

  /** 清空缓存立即关闭空闲实例；仍被租用的实例等最后一个租用释放后关闭。 */
  @Test
  void clearClosesIdleEntriesNowAndLeasedEntriesOnRelease() {
    Long leasedOwner = ids.incrementAndGet();
    PluginCatalogRuntime.Lease leased = runtime.acquire(leasedOwner, PLUGIN_ID);
    snapshotFor(ids.incrementAndGet());

    runtime.clear();

    assertEquals(List.of(0, 1), plugin.instances.stream().map(it -> it.closeCount).toList());
    assertLiveEntries(runtime, 1);
    assertNotSame(leased.snapshot(), snapshotFor(leasedOwner));
    leased.close();
    assertEquals(List.of(1, 1, 0), plugin.instances.stream().map(it -> it.closeCount).toList());
  }

  /** 多余候选关闭时抛致命错误，已取得的共享实例必须归还，否则会永久占用缓存名额。 */
  @Test
  void fatalCandidateCloseReturnsTheSharedEntry() throws Exception {
    Long owner = ids.incrementAndGet();
    BuildGate gate = new BuildGate();
    AtomicBoolean firstBuild = new AtomicBoolean(true);
    runtime.close();
    runtime =
        runtime(
            List.of(plugin),
            1,
            (id, definition, config) -> {
              if (firstBuild.getAndSet(false)) {
                gate.block();
              }
              return context();
            });

    try (var executor = Executors.newSingleThreadExecutor()) {
      var delayed = executor.submit(() -> snapshotFor(owner));
      PluginCatalogSnapshot kept;
      try {
        gate.awaitBuild();
        kept = snapshotFor(owner);
        plugin.closeFailure = new AssertionError("close failed");
      } finally {
        gate.resume.countDown();
      }
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> delayed.get(5, TimeUnit.SECONDS));
      assertSame(plugin.closeFailure, failure.getCause());
      assertCachedHolders(runtime, 0);
      assertSame(kept, snapshotFor(owner));
    }
  }

  /** 缓存上限和空闲时间必须为正数。 */
  @Test
  void cacheBoundsMustBePositive() {
    PluginRegistry registry = new PluginRegistry(List.of(plugin));
    assertThrows(
        IllegalArgumentException.class, () -> boundedRuntime(registry, 0, Duration.ofSeconds(1)));
    assertThrows(IllegalArgumentException.class, () -> boundedRuntime(registry, 1, Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class, () -> boundedRuntime(registry, 1, Duration.ofSeconds(-1)));
  }

  private static void assertCachedHolders(PluginCatalogRuntime runtime, int expected) {
    assertEquals(expected, cachedHolders(runtime));
  }

  private static int cachedHolders(PluginCatalogRuntime runtime) {
    Map<?, ?> current = (Map<?, ?>) field(runtime, "current");
    int holders = 0;
    for (Object entry : current.values()) {
      holders += (int) field(entry, "holders");
    }
    return holders;
  }

  private static void assertLiveEntries(PluginCatalogRuntime runtime, int expected) {
    assertEquals(expected, (int) field(runtime, "liveEntries"));
  }

  private static void assertRuntimeEmpty(PluginCatalogRuntime runtime) {
    assertLiveEntries(runtime, 0);
    assertTrue(((Map<?, ?>) field(runtime, "current")).isEmpty());
  }

  private static Object field(Object target, String name) {
    try {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(target);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private PluginCatalogSnapshot snapshotFor(Long owner) {
    try (var lease = runtime.acquire(owner, PLUGIN_ID)) {
      return lease.snapshot();
    }
  }

  private static final class BuildGate {
    private final CountDownLatch building = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);

    private void block() {
      building.countDown();
      try {
        assertTrue(resume.await(10, TimeUnit.SECONDS), "build did not resume");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }

    private void awaitBuild() throws InterruptedException {
      assertTrue(building.await(5, TimeUnit.SECONDS), "build did not start");
    }
  }

  private void configureRepository() {
    doAnswer(
            invocation ->
                Optional.ofNullable(
                    configurations.get(
                        new ConfigKey(invocation.getArgument(0), invocation.getArgument(1)))))
        .when(repository)
        .find(any(Long.class), anyString());
  }

  private PluginCatalogRuntime runtime(List<Plugin> plugins, int maxEntries) {
    return runtime(plugins, maxEntries, this::createContext);
  }

  private PluginCatalogRuntime runtime(
      List<Plugin> plugins, int maxEntries, PluginCatalogRuntime.Contexts pluginContexts) {
    return new PluginCatalogRuntime(
        new PluginRegistry(plugins), repository, pluginContexts, maxEntries, IDLE_TIMEOUT, clock);
  }

  private PluginCatalogRuntime boundedRuntime(
      PluginRegistry registry, int maxEntries, Duration idleTimeout) {
    return new PluginCatalogRuntime(
        registry, repository, this::createContext, maxEntries, idleTimeout, clock);
  }

  private PluginContext createContext(Long ownerUserId, Plugin definition, PluginConfig config) {
    contextOwners.add(ownerUserId);
    return context();
  }

  private static PluginContext context() {
    return new PluginContext(mock(PluginCredentialAccess.class), mock(PluginResourceGateway.class));
  }

  private void stored(Long owner, String pluginId, long revision) {
    configurations.put(
        new ConfigKey(owner, pluginId), new PluginConfigurationRow(pluginId, revision, "{}"));
  }

  private record ConfigKey(Long ownerUserId, String pluginId) {}

  private static final class TestPlugin implements Plugin {
    private final String pluginId;
    private final List<CountingInstance> instances = new CopyOnWriteArrayList<>();
    private PluginConfigSchema schema = TestPluginFixtures.EMPTY_SCHEMA;
    private RuntimeException failure;
    private boolean failTools;
    private Error closeFailure;

    private TestPlugin(String pluginId) {
      this.pluginId = pluginId;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(pluginId, pluginId, "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return schema;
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
      CountingInstance instance = new CountingInstance(closeFailure, failTools);
      instances.add(instance);
      return instance;
    }
  }

  private static final class CountingInstance implements PluginInstance {
    private final Error closeFailure;
    private int closeCount;

    private final boolean failTools;

    private CountingInstance(Error closeFailure, boolean failTools) {
      this.failTools = failTools;
      this.closeFailure = closeFailure;
    }

    @Override
    public List<PluginCapability> capabilities() {
      if (failTools) {
        throw new IllegalStateException("tool discovery failed");
      }
      return List.of();
    }

    @Override
    public void close() {
      closeCount++;
      if (closeFailure != null) {
        throw closeFailure;
      }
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
