package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthHandler;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.DeepLink;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.StaticKey;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginFunctionNamesProjection;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 插件配置、凭据与认证 attempt 三个仓储在真实 PostgreSQL 上的 SQL 契约。 */
class PluginPersistencePostgresIntegrationTest {

  private static final UUID OWNER_1 = UUID.fromString("71000000-0000-4000-8000-000000000001");
  private static final UUID OWNER_2 = UUID.fromString("71000000-0000-4000-8000-000000000002");
  private static final String PLUGIN = "alpha.plugin";
  private static final String OTHER = "beta.plugin";
  private static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");
  private static final Duration LEASE = Duration.ofMinutes(2);
  private static final String HASH_1 = "1".repeat(64);
  private static final String HASH_2 = "2".repeat(64);
  private static final String HASH_3 = "3".repeat(64);

  private static SimpleDriverDataSource dataSource;
  private static JdbcClient jdbc;

  private PluginConfigurationRepository configurations;
  private PluginCredentialRepository credentials;
  private PluginAuthAttemptRepository attempts;

  @BeforeAll
  static void connect() {
    dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
  }

  @BeforeEach
  void resetSchema() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    jdbc.sql(
            "insert into studio_user (id, username, password_hash, role)"
                + " values (:id, :username, 'test', 'USER')")
        .param("id", OWNER_1)
        .param("username", "plugin-persistence-owner-1")
        .update();
    jdbc.sql(
            "insert into studio_user (id, username, password_hash, role)"
                + " values (:id, :username, 'test', 'USER')")
        .param("id", OWNER_2)
        .param("username", "plugin-persistence-owner-2")
        .update();
    configurations = new PluginConfigurationRepository(jdbc);
    credentials = new PluginCredentialRepository(jdbc);
    attempts = new PluginAuthAttemptRepository(jdbc);
    configurations.insertIfMissing(OWNER_1, PLUGIN, "{\"enabled\":true}");
    configurations.insertIfMissing(OWNER_1, OTHER, "{}");
    configurations.insertIfMissing(OWNER_2, PLUGIN, "{}");
  }

  /** 默认值只在首次写入；保存以修订 CAS 推进。 */
  @Test
  void configurationSeedsOnceAndSavesWithRevisionCas() {
    configurations.insertIfMissing(OWNER_1, PLUGIN, "{\"enabled\":false}");
    assertEquals(
        new PluginConfigurationRow(OWNER_1, PLUGIN, 1L, "{\"enabled\":true}"),
        configurations.find(OWNER_1, PLUGIN).orElseThrow());

    assertTrue(configurations.update(OWNER_1, PLUGIN, 1L, "{\"enabled\":false}"));
    assertFalse(configurations.update(OWNER_1, PLUGIN, 1L, "{\"enabled\":true}"));
    assertEquals(
        new PluginConfigurationRow(OWNER_1, PLUGIN, 2L, "{\"enabled\":false}"),
        configurations.find(OWNER_1, PLUGIN).orElseThrow());
    List<PluginConfigurationRow> allConfigurations = configurations.findAll(OWNER_1);
    assertEquals(2, allConfigurations.size());
    assertEquals(
        Set.of(
            new PluginConfigurationRow(OWNER_1, PLUGIN, 2L, "{\"enabled\":false}"),
            new PluginConfigurationRow(OWNER_1, OTHER, 1L, "{}")),
        Set.copyOf(allConfigurations));
    assertEquals(Optional.empty(), configurations.find(OWNER_1, "ghost"));
  }

  /** 写入新凭据清空刷新状态并推进版本；调用期拒绝只作废读取时的版本。 */
  @Test
  void credentialUpsertAndRejectUseVersionCas() {
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"token\":\"a\"}", "CN", at(60), at(30));
    PluginCredentialRow first = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals(PluginCredentialStatus.CONNECTED, first.status());
    assertEquals(at(60), first.expiresAt());

    assertTrue(
        credentials.rejectUsed(OWNER_1, PLUGIN, first.generation(), first.version(), "revoked"));
    assertFalse(
        credentials.rejectUsed(OWNER_1, PLUGIN, first.generation(), first.version(), "revoked"));
    PluginCredentialRow rejected = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals(PluginCredentialStatus.REAUTH_REQUIRED, rejected.status());
    assertEquals("revoked", rejected.lastRefreshError());

    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"k\"}", null, null, null);
    PluginCredentialRow replaced = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals(PluginCredentialStatus.CONNECTED, replaced.status());
    assertNull(replaced.lastRefreshError());
    assertNull(replaced.expiresAt());
    assertEquals(rejected.version() + 1, replaced.version());
    assertNotEquals(first.generation(), replaced.generation());

    credentials.delete(OWNER_1, PLUGIN);
    assertTrue(credentials.find(OWNER_1, PLUGIN).isEmpty());
  }

  /** 旧调用保留原代次；新配置不会复用旧凭据，认证字段缺失与显式 null 不等价。 */
  @Test
  void credentialScopePinsGenerationAndChecksAuthenticationFields() {
    var plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Test", "Test"));
    when(plugin.authenticationSpec()).thenReturn(new StaticKey("key", Set.of("endpoint")));
    var store = new DatabasePluginCredentialStore(credentials, Clock.systemUTC());
    var factory = new PluginContextFactory(store, () -> null, () -> null, () -> null);
    var first = new PluginConfig(1L, "{\"enabled\":true}");
    var missing = factory.create(OWNER_1, plugin, first).credentialAccess();
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"before\"}", null, null, null);
    var old = factory.create(OWNER_1, plugin, first).credentialAccess();
    new TransactionTemplate(new DataSourceTransactionManager(dataSource))
        .executeWithoutResult(
            status -> {
              assertTrue(configurations.update(OWNER_1, PLUGIN, 1L, "{\"endpoint\":null}"));
              credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"after\"}", null, null, null);
            });
    assertThrows(PluginCredentialUnavailableException.class, missing::resolve);
    assertEquals("{\"key\":\"before\"}", old.resolve().payloadJson());
    assertFalse(old.rejectUsed(old.resolve(), "late rejection"));
    var mismatched = factory.create(OWNER_1, plugin, new PluginConfig(2L, "{}"));
    assertThrows(
        PluginCredentialUnavailableException.class, mismatched.credentialAccess()::resolve);
    var current = factory.create(OWNER_1, plugin, new PluginConfig(2L, "{\"endpoint\":null}"));
    assertEquals("{\"key\":\"after\"}", current.credentialAccess().resolve().payloadJson());
  }

  /** 在 V1 基线上联合读取配置与最新的凭据。 */
  @Test
  void findsConfigurationWithLatestCredentialOnBaseline() {
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"before\"}", null, null, null);
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"replacement\"}", null, null, null);

    var configured = credentials.findConfigured(OWNER_1, PLUGIN).orElseThrow();
    assertEquals("{\"enabled\":true}", configured.valuesJson());
    assertEquals("{\"key\":\"replacement\"}", configured.credential().payloadJson());
    assertEquals(PluginCredentialStatus.CONNECTED, configured.credential().status());
    assertEquals(1L, configured.credential().version());
  }

  /** 复用初始版本的重建行不受旧调用的迟到拒绝影响。 */
  @Test
  void lateRejectionCannotInvalidateRecreatedCredential() {
    DatabasePluginCredentialStore store =
        new DatabasePluginCredentialStore(credentials, Clock.systemUTC());
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"before\"}", null, null, null);
    var before = store.resolve(OWNER_1, PLUGIN);
    credentials.delete(OWNER_1, PLUGIN);
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"key\":\"after\"}", null, null, null);
    var after = store.resolve(OWNER_1, PLUGIN);

    assertEquals(before.version(), after.version());
    assertNotEquals(before.generation(), after.generation());
    assertFalse(store.rejectUsed(OWNER_1, before, "late rejection"));
    assertEquals(after, store.resolve(OWNER_1, PLUGIN));
    assertTrue(store.rejectUsed(OWNER_1, after, "current rejection"));
  }

  /** 同名插件行、运行快照与凭据请求均按所有者隔离。 */
  @Test
  void ownerScopedConfigurationsCatalogLeasesAndCredentialRequests() {
    assertTrue(configurations.update(OWNER_1, PLUGIN, 1L, "{}"));
    assertTrue(configurations.update(OWNER_2, PLUGIN, 1L, "{}"));
    assertTrue(configurations.update(OWNER_2, PLUGIN, 2L, "{}"));
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"token\":\"owner-one\"}", null, null, null);
    credentials.upsertConnected(OWNER_2, PLUGIN, "{\"token\":\"owner-two\"}", null, null, null);

    assertEquals(
        new PluginConfigurationRow(OWNER_1, PLUGIN, 2L, "{}"),
        configurations.find(OWNER_1, PLUGIN).orElseThrow());
    assertEquals(
        new PluginConfigurationRow(OWNER_2, PLUGIN, 3L, "{}"),
        configurations.find(OWNER_2, PLUGIN).orElseThrow());
    assertEquals(2, configurations.findAll(OWNER_1).size());
    assertEquals(1, configurations.findAll(OWNER_2).size());

    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1.0"));
    when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
    when(plugin.configurationSchema()).thenReturn(TestPluginFixtures.EMPTY_SCHEMA);
    List<UUID> credentialRequestOwners = new ArrayList<>();
    PluginContextFactory contexts =
        new PluginContextFactory(
            new DatabasePluginCredentialStore(credentials, Clock.fixed(NOW, ZoneOffset.UTC)),
            () -> null,
            () -> null,
            () -> null);
    PluginCatalogRuntime.Contexts ownerContexts =
        (ownerUserId, definition, config) -> {
          var context = contexts.create(ownerUserId, definition, config);
          context.credentialAccess().resolve();
          credentialRequestOwners.add(ownerUserId);
          return context;
        };
    when(plugin.configure(any(), any()))
        .thenAnswer(invocation -> TestPluginFixtures.emptyInstance());

    try (PluginCatalogRuntime runtime =
            new PluginCatalogRuntime(
                new PluginRegistry(List.of(plugin)),
                configurations,
                ownerContexts,
                List.of(),
                snapshot -> new Object(),
                4,
                Duration.ofMinutes(5),
                Clock.fixed(NOW, ZoneOffset.UTC));
        PluginCatalogRuntime.Lease one = runtime.acquire(OWNER_1, PLUGIN);
        PluginCatalogRuntime.Lease two = runtime.acquire(OWNER_2)) {
      assertEquals(2L, one.snapshot().revisions().get(PLUGIN));
      assertEquals(3L, two.snapshot().revisions().get(PLUGIN));
      assertEquals(new PluginConfig(2L, "{}"), one.snapshot().configuredPlugins().get(0).config());
      assertEquals(new PluginConfig(3L, "{}"), two.snapshot().configuredPlugins().get(0).config());
      assertNotEquals(one.snapshot(), two.snapshot());
    }
    assertEquals(List.of(OWNER_1, OWNER_2), credentialRequestOwners);
  }

  /** 真实配置换代时旧租约仍计入上限，空闲回收不关闭在途实例。 */
  @Test
  void generationAndIdleLeasesRespectNodeCapacity() {
    configurations.update(OWNER_1, PLUGIN, 1, "{}");
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1.0"));
    when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
    when(plugin.configurationSchema()).thenReturn(TestPluginFixtures.EMPTY_SCHEMA);
    var instances = new ArrayList<PluginInstance>();
    when(plugin.configure(any(), any()))
        .thenAnswer(
            invocation -> {
              var instance = mock(PluginInstance.class);
              instances.add(instance);
              return instance;
            });
    var contexts =
        new PluginContextFactory(
            new DatabasePluginCredentialStore(credentials, clock),
            () -> null,
            () -> null,
            () -> null);
    try (var runtime =
            new PluginCatalogRuntime(
                new PluginRegistry(List.of(plugin)),
                configurations,
                contexts::create,
                List.of(),
                snapshot -> snapshot,
                2,
                Duration.ofMinutes(5),
                clock);
        var old = runtime.acquire(OWNER_1, PLUGIN)) {
      assertTrue(configurations.update(OWNER_1, PLUGIN, 2, "{}"));
      try (var fresh = runtime.acquire(OWNER_1, PLUGIN)) {
        assertEquals(2L, old.snapshot().revisions().get(PLUGIN));
        assertEquals(3L, fresh.snapshot().revisions().get(PLUGIN));
        verify(instances.get(0), never()).close();
        var busy = assertThrows(DomainException.class, () -> runtime.acquire(OWNER_2, PLUGIN));
        assertEquals("PLUGIN_CACHE_BUSY", busy.reason());
        old.close();
        verify(instances.get(0)).close();
        try (var secondOwner = runtime.acquire(OWNER_2, PLUGIN)) {
          assertEquals(1L, secondOwner.snapshot().revisions().get(PLUGIN));
        }
        when(clock.instant()).thenReturn(NOW.plus(Duration.ofMinutes(5)));
        runtime.reapIdle();
        verify(instances.get(2)).close();
        verify(instances.get(1), never()).close();
      }
    }
  }

  /** 领取只取列出的到期行并签发租约；终结要求同一租约与版本。 */
  @Test
  void refreshLeaseLifecycle() {
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, UUID.randomUUID()).isEmpty());
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"token\":\"a\"}", "CN", at(60), at(-3));
    credentials.upsertConnected(OWNER_2, PLUGIN, "{\"token\":\"b\"}", "CN", at(60), at(-2));
    credentials.upsertConnected(OWNER_1, OTHER, "{\"token\":\"c\"}", "CN", at(60), at(-2));
    assertEquals(Optional.of(at(-3)), credentials.earliestRefreshAt(List.of(PLUGIN)));

    PluginCredentialRow claimed =
        credentials.claimDue(List.of(PLUGIN), LEASE, lease("1")).orElseThrow();
    assertEquals(OWNER_1, claimed.ownerUserId());
    assertEquals(lease("1"), claimed.refreshLeaseToken());
    assertEquals(Optional.of(at(-2)), credentials.earliestRefreshAt(List.of(PLUGIN)));
    PluginCredentialRow secondClaim =
        credentials.claimDue(List.of(PLUGIN), LEASE, lease("2")).orElseThrow();
    assertEquals(OWNER_2, secondClaim.ownerUserId());
    assertEquals(lease("2"), secondClaim.refreshLeaseToken());
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, lease("3")).isEmpty());
    assertTrue(credentials.earliestRefreshAt(List.of(PLUGIN)).isEmpty());
    assertTrue(credentials.ownsUnexpiredLease(claimed));
    assertTrue(credentials.ownsUnexpiredLease(secondClaim));

    assertTrue(
        credentials.finalizeSuccess(claimed, "{\"token\":\"c\"}", "CN", at(600), at(300), NOW));
    assertFalse(
        credentials.finalizeSuccess(claimed, "{\"token\":\"d\"}", "CN", at(600), at(300), NOW));
    PluginCredentialRow refreshed = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals("{\"token\":\"c\"}", refreshed.payloadJson());
    assertNull(refreshed.refreshLeaseToken());
    assertEquals(NOW, refreshed.lastRefreshedAt());
    assertTrue(
        credentials.finalizeSuccess(secondClaim, "{\"token\":\"d\"}", "CN", at(600), at(300), NOW));
    assertEquals(
        "{\"token\":\"d\"}", credentials.find(OWNER_2, PLUGIN).orElseThrow().payloadJson());

    PluginCredentialRow other =
        credentials.claimDue(List.of(OTHER), LEASE, lease("4")).orElseThrow();
    assertTrue(
        credentials.finalizeFailure(
            other, PluginCredentialStatus.REFRESH_FAILED, at(3600), "offline"));
    assertEquals(
        PluginCredentialStatus.REFRESH_FAILED,
        credentials.find(OWNER_1, OTHER).orElseThrow().status());
  }

  /** 过期租约收敛为结果未知，之后不再被领取。 */
  @Test
  void expiredLeasesConvergeToUncertain() {
    credentials.upsertConnected(OWNER_1, PLUGIN, "{\"token\":\"a\"}", "CN", at(60), at(-1));
    PluginCredentialRow claimed =
        credentials.claimDue(List.of(PLUGIN), LEASE, lease("expired")).orElseThrow();

    assertEquals(0, credentials.markExpiredLeasesUncertain(List.of(PLUGIN), "lost"));
    // 租约在数据库时钟下过期：旧持有者失去所有权，结果收敛为未知。
    jdbc.sql(
            "update plugin_credential set refresh_lease_until = statement_timestamp()"
                + " - interval '1 second' where plugin_id = ?")
        .params(PLUGIN)
        .update();
    assertFalse(credentials.ownsUnexpiredLease(claimed));
    // 已过期的非空租约在收敛前绝不允许被 claimDue 直接抢占重放。
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, lease("preempt")).isEmpty());
    assertEquals(1, credentials.markExpiredLeasesUncertain(List.of(PLUGIN), "lost"));
    PluginCredentialRow uncertain = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals(PluginCredentialStatus.REFRESH_UNCERTAIN, uncertain.status());
    assertNull(uncertain.refreshLeaseToken());
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, lease("next")).isEmpty());
  }

  /** 认领轮换摘要；两个阶段都检查有效期，最终只能消费精确认领一次。 */
  @Test
  void authAttemptHasOneOwnerUntilExpiry() {
    new TransactionTemplate(new DataSourceTransactionManager(dataSource))
        .executeWithoutResult(
            status -> {
              long version = configurations.lock(OWNER_1, PLUGIN).orElseThrow().version();
              attempts.replace(
                  new PluginAuthAttemptRow(OWNER_1, PLUGIN, HASH_1, version, "CN", at(60)));
              assertTrue(
                  attempts.claim(OWNER_1, PLUGIN, HASH_1, HASH_2, version, at(60)).isEmpty());
              assertTrue(
                  attempts.claim(OWNER_1, PLUGIN, HASH_1, HASH_2, version + 1, NOW).isEmpty());
              PluginAuthAttemptRow claim =
                  attempts.claim(OWNER_1, PLUGIN, HASH_1, HASH_2, version, NOW).orElseThrow();
              assertEquals(HASH_2, claim.nonceHash());
              assertTrue(attempts.claim(OWNER_1, PLUGIN, HASH_1, HASH_3, version, NOW).isEmpty());
              assertFalse(attempts.consumeClaim(claim, at(60)));
              assertFalse(
                  attempts.consumeClaim(
                      new PluginAuthAttemptRow(OWNER_1, PLUGIN, HASH_3, version, "CN", at(60)),
                      NOW));
              assertTrue(attempts.consumeClaim(claim, NOW));
              assertFalse(attempts.consumeClaim(claim, NOW));
            });
  }

  /** 相同插件的回调句柄只认领创建它的所有者 attempt。 */
  @Test
  void authHandlesAreScopedToTheirOwner() {
    try (AuthFixture auth = new AuthFixture()) {
      when(auth.handler.complete("app://owner-one"))
          .thenReturn(new PluginCredentialMaterial("CN", at(3600), at(60), "{\"owner\":\"one\"}"));
      when(auth.handler.complete("app://owner-two"))
          .thenReturn(new PluginCredentialMaterial("CN", at(3600), at(60), "{\"owner\":\"two\"}"));
      String first = auth.prepare();
      String second = auth.service.prepareAuth(OWNER_2, PLUGIN, "CN").getAuthAttemptId();

      DomainException wrongOwner =
          assertThrows(
              DomainException.class,
              () -> auth.service.completeAuth(OWNER_2, PLUGIN, first, "app://wrong-owner"));
      assertEquals(DomainErrorCode.VALIDATION, wrongOwner.code());
      verify(auth.handler, never()).complete("app://wrong-owner");

      auth.service.completeAuth(OWNER_1, PLUGIN, first, "app://owner-one");
      auth.service.completeAuth(OWNER_2, PLUGIN, second, "app://owner-two");
      assertEquals(
          "{\"owner\":\"one\"}", credentials.find(OWNER_1, PLUGIN).orElseThrow().payloadJson());
      assertEquals(
          "{\"owner\":\"two\"}", credentials.find(OWNER_2, PLUGIN).orElseThrow().payloadJson());
      assertEquals(2L, configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
      assertEquals(2L, configurations.find(OWNER_2, PLUGIN).orElseThrow().version());
      verify(auth.handler).complete("app://owner-one");
      verify(auth.handler).complete("app://owner-two");
      verify(auth.notifications).publish("plugin_changed", OWNER_1.toString());
      verify(auth.notifications).publish("plugin_changed", OWNER_2.toString());
    }
  }

  /** 断开已连接插件，既删除旧凭据也让尚未认领的回调无法进入 handler。 */
  @Test
  void disconnectInvalidatesUnclaimedAuth() {
    try (AuthFixture auth = new AuthFixture()) {
      auth.service.completeAuth(OWNER_1, PLUGIN, auth.prepare(), "app://initial");
      String oldHandle = auth.prepare();
      auth.service.disconnect(OWNER_1, PLUGIN);

      assertTrue(credentials.find(OWNER_1, PLUGIN).isEmpty());
      assertEquals(3L, configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
      verify(auth.notifications, times(2)).publish("plugin_changed", OWNER_1.toString());
      assertInvalidAuth(auth.service, oldHandle, "app://old");
      verify(auth.handler, never()).complete("app://old");
      assertEquals(
          PluginCredentialStatus.CONNECTED,
          auth.service.completeAuth(OWNER_1, PLUGIN, auth.prepare(), "app://new").getStatus());
      assertEquals(4L, configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
    }
  }

  private enum Invalidation {
    DISCONNECT,
    PREPARE,
    CONFIGURATION_CHANGE
  }

  /** 确认 handler 等待时配置锁已释放；迟到的认领不能覆盖新的登录或写回凭据。 */
  @ParameterizedTest
  @EnumSource(Invalidation.class)
  void inFlightAuthCannotFinalizeAfterInvalidation(Invalidation invalidation) throws Exception {
    try (AuthFixture auth = new AuthFixture();
        var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch resume = new CountDownLatch(1);
      when(auth.handler.complete("app://old"))
          .thenAnswer(
              invocation -> {
                entered.countDown();
                assertTrue(resume.await(20, TimeUnit.SECONDS), "handler was not released");
                return auth.material;
              });
      String oldHandle = auth.prepare();
      var pending = workers.submit(() -> assertInvalidAuth(auth.service, oldHandle, "app://old"));
      String newHandle;
      try {
        assertTrue(entered.await(10, TimeUnit.SECONDS), "handler was not entered");
        newHandle =
            workers
                .submit(
                    () -> {
                      assertInvalidAuth(auth.service, oldHandle, "app://duplicate");
                      verify(auth.handler, never()).complete("app://duplicate");
                      switch (invalidation) {
                        case DISCONNECT -> auth.service.disconnect(OWNER_1, PLUGIN);
                        case CONFIGURATION_CHANGE -> assertTrue(
                            configurations.update(OWNER_1, PLUGIN, 1L, "{}"));
                        case PREPARE -> {
                          return auth.prepare();
                        }
                      }
                      return null;
                    })
                .get(10, TimeUnit.SECONDS);
      } finally {
        resume.countDown();
      }
      pending.get(10, TimeUnit.SECONDS);
      assertTrue(credentials.find(OWNER_1, PLUGIN).isEmpty());
      assertEquals(
          invalidation == Invalidation.CONFIGURATION_CHANGE ? 2L : 1L,
          configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
      assertEquals(
          PluginCredentialStatus.CONNECTED,
          auth.service
              .completeAuth(
                  OWNER_1, PLUGIN, newHandle == null ? auth.prepare() : newHandle, "app://new")
              .getStatus());
    }
  }

  private static void assertInvalidAuth(
      PluginManagementService service, String handle, String callback) {
    DomainException error =
        assertThrows(
            DomainException.class, () -> service.completeAuth(OWNER_1, PLUGIN, handle, callback));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals("auth attempt is unknown, expired, superseded or stale", error.getMessage());
  }

  private final class AuthFixture implements AutoCloseable {
    private final PluginAuthHandler handler = mock(PluginAuthHandler.class);
    private final PluginCredentialMaterial material =
        new PluginCredentialMaterial("CN", at(3600), at(60), "{}");
    private final PluginCatalogRuntime catalog;
    private final NotificationBus notifications = mock(NotificationBus.class);
    private final PluginManagementService service;

    private AuthFixture() {
      when(handler.loginUrl("CN")).thenReturn("https://login.example/cn");
      when(handler.complete(anyString())).thenReturn(material);
      Plugin plugin = mock(Plugin.class);
      when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1.0"));
      when(plugin.authenticationSpec()).thenReturn(new DeepLink(List.of("CN")));
      when(plugin.authHandler()).thenReturn(Optional.of(handler));
      when(plugin.configurationSchema()).thenReturn(TestPluginFixtures.EMPTY_SCHEMA);
      PluginRegistry registry = new PluginRegistry(List.of(plugin));
      PluginContextFactory contexts = mock(PluginContextFactory.class);
      catalog =
          new PluginCatalogRuntime(
              registry,
              configurations,
              contexts::create,
              List.of(),
              snapshot -> new Object(),
              8,
              Duration.ofMinutes(5),
              Clock.fixed(NOW, ZoneOffset.UTC));
      Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
      PluginConfigurationService writes =
          new PluginConfigurationService(
              registry,
              configurations,
              credentials,
              attempts,
              clock,
              contexts,
              mock(PluginAgentDependencies.class),
              new DataSourceTransactionManager(dataSource),
              notifications);
      service =
          new PluginManagementService(
              registry,
              () -> catalog,
              configurations,
              credentials,
              writes,
              PluginFunctionNamesProjection.NONE,
              clock);
    }

    private String prepare() {
      return service.prepareAuth(OWNER_1, PLUGIN, "CN").getAuthAttemptId();
    }

    @Override
    public void close() {
      catalog.close();
    }
  }

  private static Instant at(long seconds) {
    return NOW.plus(seconds, ChronoUnit.SECONDS);
  }

  private static UUID lease(String value) {
    return UUID.nameUUIDFromBytes(("plugin-credential-" + value).getBytes(StandardCharsets.UTF_8));
  }
}
