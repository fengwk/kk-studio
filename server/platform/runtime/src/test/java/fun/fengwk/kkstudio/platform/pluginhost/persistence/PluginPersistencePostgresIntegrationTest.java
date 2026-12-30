package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.isNull;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.plugin.AuthProvider;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthRejectedException;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.Interactive;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.StaticKey;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialRefresher;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.support.OAuthAuthorizationCodeProvider;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.PluginProperties;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.credential.PluginCredentialRefreshService;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginResourceScope;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageFileGrantRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 插件配置、凭据与认证 attempt 三个仓储在真实 PostgreSQL 上的 SQL 契约。 */
class PluginPersistencePostgresIntegrationTest {

  private static final Long OWNER_1 = 701L;
  private static final Long OWNER_2 = 702L;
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
            "insert into user_account (id, username, password_hash, role)"
                + " values (:id, :username, 'test', 'USER')")
        .param("id", OWNER_1)
        .param("username", "plugin-persistence-owner-1")
        .update();
    jdbc.sql(
            "insert into user_account (id, username, password_hash, role)"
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

  @Test
  void downloadRequiresALiveGrantBackedByAFormalReference() {
    Long blobId = 9007199254740993L;
    Long sessionId = 808L;
    String hash = "a".repeat(64);
    var blobs = mock(StorageBlobManager.class);
    var grants = new StorageFileGrants(new StorageFileGrantRepository(jdbc), blobs);
    var storage =
        new PluginExecutionStorage(
            mock(StorageUploadService.class),
            blobs,
            mock(ToolResultHistoryMaterializer.class),
            grants);
    var blob = new StorageBlob();
    blob.setId(blobId);
    blob.setRefCount(1);
    blob.setSizeBytes(1);
    blob.setMediaType("text/plain");
    blob.setSha256(hash);
    when(blobs.getBlob(blobId)).thenReturn(blob);
    when(blobs.presignOriginalUrl(blobId))
        .thenReturn(
            StoragePresignedUrlDTO.builder().url("https://storage.example.invalid/file").build());
    var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.executeWithoutResult(
        status -> {
          jdbc.sql(
                  "insert into storage_blob(id,sha256,size_bytes,media_type,ref_count) values (?,?,1,'text/plain',1)")
              .params(blobId, hash)
              .update();
          assertThrows(DomainException.class, () -> grants.issue(blobId));
          jdbc.sql("insert into harness_session(id,title) values (?, 'fixture')")
              .param(sessionId)
              .update();
          jdbc.sql("insert into session_blob_ref(session_id,blob_id) values (?,?)")
              .params(sessionId, blobId)
              .update();
          UUID token = grants.issue(blobId);
          var ref =
              new ResourceRef(
                  ResourceRef.sessionResourceUri(token), "text/plain", "file.txt", 1L, hash);
          var result = new PluginTool.Result(List.of(new ResourceResultContent(ref)), false);
          try (var scope = PluginResourceScope.enter(sessionId, Set.of())) {
            assertEquals("download", storage.project(sessionId, result).getFirst().get("type"));
            jdbc.sql("delete from session_blob_ref where session_id=? and blob_id=?")
                .params(sessionId, blobId)
                .update();
            assertThrows(IllegalArgumentException.class, () -> storage.project(sessionId, result));
            verify(blobs, times(1)).presignOriginalUrl(blobId);
          }
          status.setRollbackOnly();
        });
  }

  private static String budgetObject(String marker) {
    String prefix = "{\"nested\":{\"items\":[true,2.00]},\"text\":\"界" + marker;
    return prefix + "x".repeat(65536 - prefix.getBytes(StandardCharsets.UTF_8).length - 2) + "\"}";
  }

  @Test
  void configurationJsonBudgetSurvivesInsertAndReread() {
    var first = new PluginConfig(1, budgetObject("a"));
    var next = new PluginConfig(2, budgetObject("b"));
    configurations.insertIfMissing(OWNER_2, OTHER, first.valuesJson());
    var row = configurations.find(OWNER_2, OTHER).orElseThrow();
    assertEquals(first, new PluginConfig(row.version(), row.valuesJson()));
    assertTrue(configurations.update(OWNER_2, OTHER, 1L, next.valuesJson()));
    credentials.upsertConnected(
        OWNER_2, OTHER, "{}", PluginCredentialKind.STATIC_KEY, null, null, null);
    assertEquals(
        next.valuesJson(), credentials.findConfigured(OWNER_2, OTHER).orElseThrow().valuesJson());
  }

  @Test
  void credentialJsonBudgetSurvivesUpsertAndRefresh() {
    Instant now = Instant.now();
    var first =
        new PluginCredentialMaterial(
            PluginCredentialKind.INTERACTIVE,
            "CN",
            now.plusSeconds(60),
            now.minusSeconds(5),
            budgetObject("a"));
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        first.payloadJson(),
        first.kind(),
        first.region(),
        first.expiresAt(),
        first.nextRefreshAt());
    var claimed = credentials.claimDue(List.of(PLUGIN), LEASE, lease("1")).orElseThrow();
    assertTrue(first.payloadJson().equals(claimed.payloadJson()));
    String next = budgetObject("b");
    assertTrue(
        credentials.finalizeSuccess(
            claimed, next, "CN", now.plusSeconds(600), now.plusSeconds(300), now));
    assertTrue(next.equals(credentials.find(OWNER_1, PLUGIN).orElseThrow().payloadJson()));
  }

  @Test
  void jsonBudgetAndStrictObjectsAreEnforcedAtBothBoundaries() {
    for (String invalid :
        List.of(budgetObject("a") + " ", "[]", "null", "{\"nested\":{\"a\":1,\"a\":2}}")) {
      assertThrows(IllegalArgumentException.class, () -> new PluginConfig(1, invalid));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new PluginCredentialMaterial(
                  PluginCredentialKind.STATIC_KEY, null, null, null, invalid));
      assertThrows(
          DataIntegrityViolationException.class,
          () -> configurations.update(OWNER_1, PLUGIN, 1L, invalid));
      assertThrows(
          DataIntegrityViolationException.class,
          () ->
              credentials.upsertConnected(
                  OWNER_1, PLUGIN, invalid, PluginCredentialKind.STATIC_KEY, null, null, null));
    }
  }

  /** 默认值只在首次写入；保存以修订 CAS 推进。 */
  @Test
  void configurationSeedsOnceAndSavesWithRevisionCas() {
    configurations.insertIfMissing(OWNER_1, PLUGIN, "{\"enabled\":false}");
    assertEquals(
        new PluginConfigurationRow(PLUGIN, 1L, "{\"enabled\":true}"),
        configurations.find(OWNER_1, PLUGIN).orElseThrow());

    assertTrue(configurations.update(OWNER_1, PLUGIN, 1L, "{\"enabled\":false}"));
    assertFalse(configurations.update(OWNER_1, PLUGIN, 1L, "{\"enabled\":true}"));
    assertEquals(
        new PluginConfigurationRow(PLUGIN, 2L, "{\"enabled\":false}"),
        configurations.find(OWNER_1, PLUGIN).orElseThrow());
    List<PluginConfigurationRow> allConfigurations = configurations.findAll(OWNER_1);
    assertEquals(2, allConfigurations.size());
    assertEquals(
        Set.of(
            new PluginConfigurationRow(PLUGIN, 2L, "{\"enabled\":false}"),
            new PluginConfigurationRow(OTHER, 1L, "{}")),
        Set.copyOf(allConfigurations));
    assertEquals(Optional.empty(), configurations.find(OWNER_1, "ghost"));
  }

  /** 写入新凭据清空刷新状态并推进版本；调用期拒绝只作废读取时的版本。 */
  @Test
  void credentialUpsertAndRejectUseVersionCas() {
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"a\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(30));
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

    credentials.upsertConnected(
        OWNER_1, PLUGIN, "{\"key\":\"k\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    PluginCredentialRow replaced = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals(PluginCredentialStatus.CONNECTED, replaced.status());
    assertNull(replaced.lastRefreshError());
    assertNull(replaced.expiresAt());
    assertEquals(rejected.version() + 1, replaced.version());
    assertNotEquals(first.generation(), replaced.generation());

    credentials.delete(OWNER_1, PLUGIN);
    assertTrue(credentials.find(OWNER_1, PLUGIN).isEmpty());
  }

  /** 配置换代使旧 scope 失效；认证字段缺失与显式 null 不等价。 */
  @Test
  void credentialScopePinsGenerationAndChecksAuthenticationFields() {
    var plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Test", "Test"));
    when(plugin.authenticationSpec()).thenReturn(new StaticKey("key", Set.of("endpoint")));
    var store = new DatabasePluginCredentialStore(credentials, Clock.systemUTC());
    var factory = new PluginContextFactory(store, mock(PluginResourceGateway.class));
    var first = new PluginConfig(1L, "{\"enabled\":true}");
    var missing = factory.create(OWNER_1, plugin, first).credentialAccess();
    credentials.upsertConnected(
        OWNER_1, PLUGIN, "{\"key\":\"before\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    assertUnavailable(missing, PluginCredentialUnavailableReason.NOT_CONNECTED);
    var old = factory.create(OWNER_1, plugin, first).credentialAccess();
    var beforeUpdate = old.resolve();
    new TransactionTemplate(new DataSourceTransactionManager(dataSource))
        .executeWithoutResult(
            status -> {
              assertTrue(configurations.update(OWNER_1, PLUGIN, 1L, "{\"endpoint\":null}"));
              credentials.upsertConnected(
                  OWNER_1,
                  PLUGIN,
                  "{\"key\":\"after\"}",
                  PluginCredentialKind.STATIC_KEY,
                  null,
                  null,
                  null);
            });
    assertUnavailable(old, PluginCredentialUnavailableReason.NOT_CONNECTED);
    assertFalse(old.rejectUsed(beforeUpdate, "late rejection"));
    var mismatched = factory.create(OWNER_1, plugin, new PluginConfig(2L, "{}"));
    assertUnavailable(
        mismatched.credentialAccess(), PluginCredentialUnavailableReason.NOT_CONNECTED);
    var current = factory.create(OWNER_1, plugin, new PluginConfig(2L, "{\"endpoint\":null}"));
    assertEquals("{\"key\":\"after\"}", current.credentialAccess().resolve().payloadJson());
  }

  /** 每种生产写入路径都撤销旧 scope；只有新 scope 能看到保留或替换后的密钥。 */
  @ParameterizedTest
  @EnumSource(CredentialChange.class)
  void configurationWritesRevokeTheOldScope(CredentialChange change) {
    Plugin plugin = staticKeyPlugin();
    when(plugin.configure(any(), any())).thenAnswer(call -> TestPluginFixtures.emptyInstance());
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    var contexts =
        new PluginContextFactory(
            new DatabasePluginCredentialStore(credentials, clock),
            mock(PluginResourceGateway.class));
    var service = configurationService(plugin, contexts, mock(NotificationBus.class));

    long revision =
        service.configure(
            OWNER_1,
            OTHER,
            1L,
            "{}",
            Map.of("key", new SecretUpdate(SecretUpdate.Operation.SET, "before")),
            false);
    var old = currentAccess(contexts, plugin);
    var used = old.resolve();
    assertEquals("{\"key\":\"before\"}", used.payloadJson());

    switch (change) {
      case DISCONNECT -> service.disconnect(OWNER_1, OTHER);
      case CLEAR -> service.configure(
          OWNER_1, OTHER, revision, "{}", Map.of("key", SecretUpdate.clear()), false);
      case ROTATE -> service.configure(
          OWNER_1,
          OTHER,
          revision,
          "{}",
          Map.of("key", new SecretUpdate(SecretUpdate.Operation.SET, "after")),
          false);
      case KEEP -> service.configure(OWNER_1, OTHER, revision, "{}", Map.of(), false);
    }

    assertUnavailable(old, PluginCredentialUnavailableReason.NOT_CONNECTED);
    var current = currentAccess(contexts, plugin);
    if (change == CredentialChange.DISCONNECT || change == CredentialChange.CLEAR) {
      assertUnavailable(current, PluginCredentialUnavailableReason.NOT_CONNECTED);
      service.configure(
          OWNER_1,
          OTHER,
          revision + 1,
          "{}",
          Map.of("key", new SecretUpdate(SecretUpdate.Operation.SET, "after")),
          false);
      assertUnavailable(current, PluginCredentialUnavailableReason.NOT_CONNECTED);
      current = currentAccess(contexts, plugin);
      assertEquals(used.version(), current.resolve().version());
    }
    // A late provider rejection of the original snapshot must not invalidate its successor.
    assertFalse(old.rejectUsed(used, "late provider rejection"));
    var successor = current.resolve();
    assertNotEquals(used.generation(), successor.generation());
    assertEquals(
        change == CredentialChange.KEEP ? "{\"key\":\"before\"}" : "{\"key\":\"after\"}",
        successor.payloadJson());
  }

  /** 候选校验阻塞时配置行仍可锁定，期间发生的凭据版本变化会拒绝保存。 */
  @Test
  void blockedValidationLeavesConfigurationUnlockedAndRejectsConcurrentCredentialChange()
      throws Exception {
    Plugin plugin = staticKeyPlugin();
    var validating = new CountDownLatch(1);
    var finishValidation = new CountDownLatch(1);
    when(plugin.configure(any(), any()))
        .thenAnswer(
            call -> {
              validating.countDown();
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertTrue(finishValidation.await(10, TimeUnit.SECONDS));
              return TestPluginFixtures.emptyInstance();
            });
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    var contexts =
        new PluginContextFactory(
            new DatabasePluginCredentialStore(credentials, clock),
            mock(PluginResourceGateway.class));
    NotificationBus notifications = mock(NotificationBus.class);
    var service = configurationService(plugin, contexts, notifications);
    credentials.upsertConnected(
        OWNER_1, OTHER, "{\"key\":\"before\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    var before = credentials.find(OWNER_1, OTHER).orElseThrow();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var save =
          executor.submit(
              () ->
                  assertThrows(
                      DomainException.class,
                      () -> service.configure(OWNER_1, OTHER, 1L, "{}", Map.of(), false)));
      try {
        assertTrue(validating.await(10, TimeUnit.SECONDS));
        new TransactionTemplate(new DataSourceTransactionManager(dataSource))
            .executeWithoutResult(
                status -> {
                  assertEquals(
                      1L,
                      jdbc.sql(
                              """
                      select version from plugin_configuration
                      where owner_user_id = ? and plugin_id = ? for update nowait
                      """)
                          .param(OWNER_1)
                          .param(OTHER)
                          .query(Long.class)
                          .single());
                  assertTrue(
                      credentials.rejectUsed(
                          OWNER_1, OTHER, before.generation(), before.version(), "rejected"));
                });
      } finally {
        finishValidation.countDown();
      }
      assertEquals(DomainErrorCode.VERSION_CONFLICT, save.get(10, TimeUnit.SECONDS).code());
    }
    assertEquals(1L, configurations.find(OWNER_1, OTHER).orElseThrow().version());
    assertEquals(before.version() + 1, credentials.find(OWNER_1, OTHER).orElseThrow().version());
    verify(notifications, never()).publish(anyString(), anyString());
  }

  private static Plugin staticKeyPlugin() {
    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(OTHER, "Static key", "1.0"));
    when(plugin.authenticationSpec()).thenReturn(new StaticKey("key", Set.of()));
    when(plugin.configurationSchema())
        .thenReturn(TestPluginFixtures.emptySchemaWithSecrets(Map.of("key", "Test key")));
    return plugin;
  }

  private PluginConfigurationService configurationService(
      Plugin plugin, PluginContextFactory contexts, NotificationBus notificationBus) {
    return new PluginConfigurationService(
        new PluginRegistry(List.of(plugin)),
        configurations,
        credentials,
        attempts,
        contexts,
        new DataSourceTransactionManager(dataSource),
        notificationBus);
  }

  private enum CredentialChange {
    DISCONNECT,
    CLEAR,
    ROTATE,
    KEEP
  }

  private PluginCredentialAccess currentAccess(PluginContextFactory contexts, Plugin plugin) {
    var row = configurations.find(OWNER_1, plugin.descriptor().pluginId()).orElseThrow();
    return contexts
        .create(OWNER_1, plugin, new PluginConfig(row.version(), row.valuesJson()))
        .credentialAccess();
  }

  private static void assertUnavailable(
      PluginCredentialAccess access, PluginCredentialUnavailableReason reason) {
    assertEquals(
        reason, assertThrows(PluginCredentialUnavailableException.class, access::resolve).reason());
  }

  /** 已创建的生产 scope 在刷新租约期间拒绝解析，完成后跟随同代新版本与 payload。 */
  @Test
  void productionCredentialScopeTracksSuccessfulRefreshAndRejectsInFlightResolution() {
    Instant now = Instant.now();
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"old\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        now.plusSeconds(3600),
        now.minusSeconds(5));
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    var access = credentialAccess(clock);
    var before = access.resolve();
    PluginCredentialRefreshService refresh =
        refreshService(
            snapshot -> {
              assertEquals(before.generation(), snapshot.generation());
              assertUnavailable(access, PluginCredentialUnavailableReason.AUTH_REFRESHING);
              return new PluginCredentialMaterial(
                  PluginCredentialKind.INTERACTIVE,
                  "CN",
                  now.plusSeconds(7200),
                  now.plusSeconds(3600),
                  "{\"token\":\"new\"}");
            },
            clock);

    assertEquals(1, refresh.refreshOnce());

    var after = access.resolve();
    assertEquals(before.generation(), after.generation());
    assertTrue(after.version() > before.version());
    assertEquals("{\"token\":\"new\"}", after.payloadJson());
  }

  @Test
  void disabledOwnerDoesNotRefreshAndKeepsCredential() {
    Instant now = Instant.now();
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"old\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        now.plusSeconds(3600),
        now.minusSeconds(5));
    PluginCredentialRow original = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    PluginCredentialRefresher refresher = mock(PluginCredentialRefresher.class);
    when(refresher.refresh(any()))
        .thenReturn(
            new PluginCredentialMaterial(
                PluginCredentialKind.INTERACTIVE,
                "CN",
                now.plusSeconds(7200),
                now.plusSeconds(3600),
                "{\"token\":\"new\"}"));
    PluginCredentialRefreshService refresh =
        refreshService(refresher, Clock.fixed(now, ZoneOffset.UTC));

    disableOwner(OWNER_1);

    // The old claim query would send a refresh for this due credential despite disablement.
    int finalized = refresh.refreshOnce();
    verify(refresher, never()).refresh(any());
    assertEquals(0, finalized);
    assertTrue(refresh.earliestRefreshAt().isEmpty());
    assertTrue(credentials.find(OWNER_1, PLUGIN).isEmpty());
    assertTrue(credentials.findConfigured(OWNER_1, PLUGIN).isEmpty());

    jdbc.sql("update user_account set disabled_at = null where id = ?").params(OWNER_1).update();
    assertEquals(original, credentials.find(OWNER_1, PLUGIN).orElseThrow());
    assertEquals(Optional.of(original.nextRefreshAt()), refresh.earliestRefreshAt());
  }

  @Test
  void disablingOwnerRevokesAlreadyClaimedRefresh() {
    Instant now = Instant.now();
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"old\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        now.plusSeconds(3600),
        now.minusSeconds(5));
    PluginCredentialRow claimed =
        credentials.claimDue(List.of(PLUGIN), LEASE, lease("disable")).orElseThrow();

    disableOwner(OWNER_1);

    // The old lease checks accepted a matching lease even after its owner was disabled.
    assertFalse(credentials.ownsUnexpiredLease(claimed));
    assertFalse(
        credentials.finalizeSuccess(
            claimed,
            "{\"token\":\"new\"}",
            "CN",
            now.plusSeconds(7200),
            now.plusSeconds(3600),
            now));
    assertFalse(
        credentials.finalizeFailure(
            claimed, PluginCredentialStatus.REAUTH_REQUIRED, claimed.nextRefreshAt(), "rejected"));

    jdbc.sql(
            "update plugin_credential set refresh_lease_until = statement_timestamp()"
                + " - interval '1 second' where owner_user_id = ? and plugin_id = ?")
        .params(OWNER_1, PLUGIN)
        .update();
    assertTrue(credentials.earliestRefreshAt(List.of(PLUGIN)).isEmpty());
    assertEquals(0, credentials.markExpiredLeasesUncertain(List.of(PLUGIN), "lost"));
  }

  private void disableOwner(Long ownerUserId) {
    jdbc.sql("update user_account set disabled_at = statement_timestamp() where id = ?")
        .params(ownerUserId)
        .update();
  }

  /** 生产刷新服务把确定拒绝与未知结果分别收敛为不可解析状态。 */
  @ParameterizedTest
  @EnumSource(RefreshFailure.class)
  void productionCredentialScopeRejectsRefreshFailureStates(RefreshFailure failure) {
    Instant now = Instant.now();
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"old\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        now.plusSeconds(3600),
        now.minusSeconds(5));
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    var access = credentialAccess(clock);
    PluginCredentialRefreshService refresh =
        refreshService(
            snapshot -> {
              if (failure == RefreshFailure.REJECTED) {
                throw new PluginAuthRejectedException(
                    "provider rejected credential", new IllegalStateException("cause"));
              }
              throw new IllegalStateException("refresh outcome unknown");
            },
            clock);

    assertEquals(1, refresh.refreshOnce());
    assertUnavailable(access, failure.reason);
  }

  /** 解析每次使用受控 Clock 核验过期，不依赖后台状态写入。 */
  @Test
  void productionCredentialScopeRejectsCredentialAfterClockPassesExpiry() {
    Instant now = Instant.now();
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"expires\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        now.plusSeconds(30),
        now.plusSeconds(3600));
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenReturn(now, now.plusSeconds(31));
    var access = credentialAccess(clock);

    assertEquals("{\"token\":\"expires\"}", access.resolve().payloadJson());
    assertUnavailable(access, PluginCredentialUnavailableReason.EXPIRED);
  }

  private PluginCredentialAccess credentialAccess(Clock clock) {
    Plugin plugin = refreshPlugin(Optional.empty());
    PluginContextFactory contexts =
        new PluginContextFactory(
            new DatabasePluginCredentialStore(credentials, clock),
            mock(PluginResourceGateway.class));
    return currentAccess(contexts, plugin);
  }

  private PluginCredentialRefreshService refreshService(
      PluginCredentialRefresher refresher, Clock clock) {
    return new PluginCredentialRefreshService(
        new PluginRegistry(List.of(refreshPlugin(Optional.of(refresher)))),
        credentials,
        new PluginProperties(),
        clock);
  }

  private Plugin refreshPlugin(Optional<PluginCredentialRefresher> refresher) {
    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1.0"));
    AuthProvider provider = mock(AuthProvider.class);
    when(plugin.authenticationSpec()).thenReturn(new Interactive(List.of("CN"), provider));
    when(plugin.refresher()).thenReturn(refresher);
    return plugin;
  }

  private enum RefreshFailure {
    REJECTED(PluginCredentialUnavailableReason.REAUTH_REQUIRED),
    UNKNOWN(PluginCredentialUnavailableReason.REFRESH_UNCERTAIN);

    private final PluginCredentialUnavailableReason reason;

    RefreshFailure(PluginCredentialUnavailableReason reason) {
      this.reason = reason;
    }
  }

  /** 在 V1 基线上联合读取配置与最新的凭据。 */
  @Test
  void findsConfigurationWithLatestCredentialOnBaseline() {
    credentials.upsertConnected(
        OWNER_1, PLUGIN, "{\"key\":\"before\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"key\":\"replacement\"}",
        PluginCredentialKind.STATIC_KEY,
        null,
        null,
        null);

    var configured = credentials.findConfigured(OWNER_1, PLUGIN).orElseThrow();
    assertEquals("{\"enabled\":true}", configured.valuesJson());
    assertEquals("{\"key\":\"replacement\"}", configured.credential().payloadJson());
    assertEquals(PluginCredentialStatus.CONNECTED, configured.credential().status());
    assertEquals(1L, configured.credential().version());
  }

  /** 复用初始版本的重建行不受旧调用的迟到拒绝影响。 */
  @Test
  void lateRejectionCannotInvalidateRecreatedCredential() {
    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1"));
    when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
    PluginConfig config = new PluginConfig(1L, "{\"enabled\":true}");

    DatabasePluginCredentialStore store =
        new DatabasePluginCredentialStore(credentials, Clock.systemUTC());
    credentials.upsertConnected(
        OWNER_1, PLUGIN, "{\"key\":\"before\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    var before = store.scope(OWNER_1, plugin, config).resolve();
    credentials.delete(OWNER_1, PLUGIN);
    credentials.upsertConnected(
        OWNER_1, PLUGIN, "{\"key\":\"after\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    var after = store.scope(OWNER_1, plugin, config).resolve();

    assertEquals(before.version(), after.version());
    assertNotEquals(before.generation(), after.generation());
    assertFalse(store.rejectUsed(OWNER_1, before, "late rejection"));
    assertEquals(after, store.scope(OWNER_1, plugin, config).resolve());
    assertTrue(store.rejectUsed(OWNER_1, after, "current rejection"));
  }

  /** 同名插件行、运行快照与凭据请求均按所有者隔离。 */
  @Test
  void ownerScopedConfigurationsCatalogLeasesAndCredentialRequests() {
    assertTrue(configurations.update(OWNER_1, PLUGIN, 1L, "{}"));
    assertTrue(configurations.update(OWNER_2, PLUGIN, 1L, "{}"));
    assertTrue(configurations.update(OWNER_2, PLUGIN, 2L, "{}"));
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"owner-one\"}",
        PluginCredentialKind.STATIC_KEY,
        null,
        null,
        null);
    credentials.upsertConnected(
        OWNER_2,
        PLUGIN,
        "{\"token\":\"owner-two\"}",
        PluginCredentialKind.STATIC_KEY,
        null,
        null,
        null);

    assertEquals(
        new PluginConfigurationRow(PLUGIN, 2L, "{}"),
        configurations.find(OWNER_1, PLUGIN).orElseThrow());
    assertEquals(
        new PluginConfigurationRow(PLUGIN, 3L, "{}"),
        configurations.find(OWNER_2, PLUGIN).orElseThrow());
    assertEquals(2, configurations.findAll(OWNER_1).size());
    assertEquals(1, configurations.findAll(OWNER_2).size());

    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1.0"));
    when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
    when(plugin.configurationSchema()).thenReturn(TestPluginFixtures.EMPTY_SCHEMA);
    List<Long> credentialRequestOwners = new ArrayList<>();
    PluginContextFactory contexts =
        new PluginContextFactory(
            new DatabasePluginCredentialStore(credentials, Clock.fixed(NOW, ZoneOffset.UTC)),
            mock(PluginResourceGateway.class));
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
                4,
                Duration.ofMinutes(5),
                Clock.fixed(NOW, ZoneOffset.UTC));
        PluginCatalogRuntime.Lease one = runtime.acquire(OWNER_1, PLUGIN);
        PluginCatalogRuntime.Lease two = runtime.acquire(OWNER_2)) {
      assertEquals(
          2L,
          one.snapshot().configuredPlugins().stream()
              .collect(
                  Collectors.toMap(
                      configured -> configured.descriptor().pluginId(),
                      configured -> configured.config().revision()))
              .get(PLUGIN));
      assertEquals(
          3L,
          two.snapshot().configuredPlugins().stream()
              .collect(
                  Collectors.toMap(
                      configured -> configured.descriptor().pluginId(),
                      configured -> configured.config().revision()))
              .get(PLUGIN));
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
            mock(PluginResourceGateway.class));
    try (var runtime =
            new PluginCatalogRuntime(
                new PluginRegistry(List.of(plugin)),
                configurations,
                contexts::create,
                2,
                Duration.ofMinutes(5),
                clock);
        var old = runtime.acquire(OWNER_1, PLUGIN)) {
      assertTrue(configurations.update(OWNER_1, PLUGIN, 2, "{}"));
      try (var fresh = runtime.acquire(OWNER_1, PLUGIN)) {
        assertEquals(
            2L,
            old.snapshot().configuredPlugins().stream()
                .collect(
                    Collectors.toMap(
                        configured -> configured.descriptor().pluginId(),
                        configured -> configured.config().revision()))
                .get(PLUGIN));
        assertEquals(
            3L,
            fresh.snapshot().configuredPlugins().stream()
                .collect(
                    Collectors.toMap(
                        configured -> configured.descriptor().pluginId(),
                        configured -> configured.config().revision()))
                .get(PLUGIN));
        verify(instances.get(0), never()).close();
        var busy = assertThrows(DomainException.class, () -> runtime.acquire(OWNER_2, PLUGIN));
        assertEquals("PLUGIN_CACHE_BUSY", busy.reason());
        old.close();
        verify(instances.get(0)).close();
        try (var secondOwner = runtime.acquire(OWNER_2, PLUGIN)) {
          assertEquals(
              1L,
              secondOwner.snapshot().configuredPlugins().stream()
                  .collect(
                      Collectors.toMap(
                          configured -> configured.descriptor().pluginId(),
                          configured -> configured.config().revision()))
                  .get(PLUGIN));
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
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"a\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(-3));
    credentials.upsertConnected(
        OWNER_2,
        PLUGIN,
        "{\"token\":\"b\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(-2));
    credentials.upsertConnected(
        OWNER_1,
        OTHER,
        "{\"token\":\"c\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(-2));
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
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"a\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(-1));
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
    PluginCredentialRow expired = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertFalse(
        credentials.finalizeFailure(
            claimed, PluginCredentialStatus.REFRESH_FAILED, at(3600), "offline"));
    assertEquals(expired, credentials.find(OWNER_1, PLUGIN).orElseThrow());
    // 已过期的非空租约在收敛前绝不允许被 claimDue 直接抢占重放。
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, lease("preempt")).isEmpty());
    assertEquals(1, credentials.markExpiredLeasesUncertain(List.of(PLUGIN), "lost"));
    PluginCredentialRow uncertain = credentials.find(OWNER_1, PLUGIN).orElseThrow();
    assertEquals(PluginCredentialStatus.REFRESH_UNCERTAIN, uncertain.status());
    assertNull(uncertain.refreshLeaseToken());
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, lease("next")).isEmpty());
  }

  @Test
  void refreshSuccessCannotWriteAfterLeaseExpiresDuringRowLockWait() throws Exception {
    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"original\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(-1));
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      PluginCredentialRow claimed =
          credentials
              .claimDue(List.of(PLUGIN), Duration.ofSeconds(5), lease("waiting"))
              .orElseThrow();
      var finalized =
          transaction.execute(
              ignored -> {
                credentials.lock(OWNER_1, PLUGIN).orElseThrow();
                var pending =
                    executor.submit(
                        () ->
                            credentials.finalizeSuccess(
                                claimed, "{\"token\":\"renewed\"}", "CN", at(600), at(300), NOW));
                long waitLimit = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!jdbc.sql(
                        "select exists (select 1 from pg_locks"
                            + " where not granted and pg_backend_pid() = any(pg_blocking_pids(pid)))")
                    .query(Boolean.class)
                    .single()) {
                  assertFalse(pending.isDone(), "finalizer did not wait for the credential lock");
                  assertTrue(System.nanoTime() < waitLimit, "finalizer never reached the lock");
                }
                assertTrue(credentials.ownsUnexpiredLease(claimed));
                jdbc.sql("select 1 from pg_sleep_until(:deadline)")
                    .param("deadline", claimed.refreshLeaseUntil().atOffset(ZoneOffset.UTC))
                    .query(Integer.class)
                    .single();
                return pending;
              });
      assertFalse(finalized.get(10, TimeUnit.SECONDS));
      assertEquals(claimed, credentials.find(OWNER_1, PLUGIN).orElseThrow());
    }
  }

  @Test
  void authAttemptHasOneOwnerAndKeepsOnlyAnAttemptReceipt() {
    long version = configurations.find(OWNER_1, PLUGIN).orElseThrow().version();
    var challenge =
        new PluginAuthAttemptRow(
            OWNER_1, PLUGIN, HASH_1, null, version, null, HASH_3, "v".repeat(43), null);
    attempts.replace(challenge, Duration.ofMinutes(10));
    assertTrue(attempts.claim(challenge(HASH_1, version + 1), HASH_2).isEmpty());
    var claim = attempts.claim(challenge, HASH_2).orElseThrow();
    assertEquals(
        PluginAuthStatus.PROCESSING, attempts.findByState(PLUGIN, HASH_3).orElseThrow().status());
    assertTrue(attempts.claim(challenge, HASH_2).isEmpty());
    assertTrue(attempts.finish(claim, PluginAuthStatus.SUCCEEDED, version));
    assertFalse(attempts.finish(claim, PluginAuthStatus.SUCCEEDED, version));
    var receipt = attempts.find(OWNER_1, PLUGIN, HASH_1).orElseThrow();
    assertEquals(PluginAuthStatus.SUCCEEDED, receipt.status());
    assertNull(receipt.verifier());
    assertNull(receipt.claimHash());
  }

  @Test
  void authAttemptDatabaseRejectsVerifierWithoutStateAndTerminalClaim() {
    attempts.replace(challenge(HASH_1, 1L), Duration.ofMinutes(10));
    for (String assignment :
        List.of(
            "verifier = repeat('v', 43)", "claim_hash = repeat('d', 64), outcome = 'SUCCEEDED'")) {
      var error =
          assertThrows(
              DataIntegrityViolationException.class,
              () -> jdbc.sql("update plugin_auth_attempt set " + assignment).update());
      assertTrue(error.getMessage().contains("ck_plugin_auth_attempt_shape"));
    }
  }

  private static PluginAuthAttemptRow challenge(String hash, long version) {
    return new PluginAuthAttemptRow(OWNER_1, PLUGIN, hash, null, version, "CN", null, null, null);
  }

  /** 并发回调只有一个认领赢家；新挑战覆盖后旧认领立即失效。 */
  @Test
  void concurrentClaimHasSingleWinnerAndReplaceInvalidatesOldClaim() throws Exception {
    long version = configurations.lock(OWNER_1, PLUGIN).orElseThrow().version();
    attempts.replace(challenge(HASH_1, version), Duration.ofMinutes(10));
    List<Callable<Optional<PluginAuthAttemptRow>>> callbacks =
        IntStream.range(0, 8)
            .mapToObj(
                i ->
                    (Callable<Optional<PluginAuthAttemptRow>>)
                        () -> attempts.claim(challenge(HASH_1, version), HASH_2))
            .toList();
    List<Optional<PluginAuthAttemptRow>> results;
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      results =
          executor.invokeAll(callbacks).stream()
              .map(
                  future -> {
                    try {
                      return future.get();
                    } catch (Exception e) {
                      throw new IllegalStateException(e);
                    }
                  })
              .toList();
    }
    assertEquals(1L, results.stream().filter(Optional::isPresent).count());
    PluginAuthAttemptRow oldClaim =
        results.stream().flatMap(Optional::stream).findFirst().orElseThrow();

    attempts.replace(challenge(HASH_3, version), Duration.ofMinutes(10));

    assertFalse(attempts.finish(oldClaim, PluginAuthStatus.SUCCEEDED, oldClaim.configVersion()));
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from plugin_auth_attempt"
                    + " where nonce_hash is not null and claim_hash is null")
            .query(Long.class)
            .single());
    assertTrue(attempts.claim(challenge(HASH_1, version), HASH_2).isEmpty());
  }

  /** 并发提交同一回调句柄：只有一份 complete 生效，失败的重放不能再次进入 handler。 */
  @Test
  void concurrentCompleteAuthCommitsOnlyOnce() throws Exception {
    try (AuthFixture auth = new AuthFixture();
        var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      String handle = auth.prepare();
      List<Callable<PluginAuthStatus>> calls =
          IntStream.range(0, 6)
              .mapToObj(
                  i ->
                      (Callable<PluginAuthStatus>)
                          () -> auth.service.completeAuth(OWNER_1, PLUGIN, handle, "app://race"))
              .toList();
      for (var future : workers.invokeAll(calls)) {
        assertTrue(
            Set.of(PluginAuthStatus.PROCESSING, PluginAuthStatus.SUCCEEDED)
                .contains(future.get(20, TimeUnit.SECONDS)));
      }
      assertEquals(PluginAuthStatus.SUCCEEDED, auth.service.authStatus(OWNER_1, PLUGIN, handle));
      verify(auth.handler, times(1)).completeLogin("CN", "app://race", null);
      assertEquals(2L, configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
    }
  }

  @Test
  void oauthAutoAndManualShareOneClaimAndLostExchangeDoesNotReplaceCredential() throws Exception {
    jdbc.sql("delete from plugin_configuration where owner_user_id = ? and plugin_id = ?")
        .params(OWNER_1, PLUGIN)
        .update();
    assertTrue(configurations.find(OWNER_1, PLUGIN).isEmpty());

    URI callback = URI.create("https://studio.example.invalid/plugin-auth/" + PLUGIN + "/callback");
    PluginHttpClient transport = mock(PluginHttpClient.class);
    var provider =
        new OAuthAuthorizationCodeProvider(
            URI.create("https://login.example.invalid/authorize"),
            URI.create("https://login.example.invalid/token"),
            callback,
            "fixture-client",
            null,
            List.of("read"),
            transport,
            Clock.fixed(NOW, ZoneOffset.UTC));
    CountDownLatch sent = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(transport.send(any(), any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertFalse(authAttemptHasVerifier());
              sent.countDown();
              await(release);
              return new PluginHttpClient.Response(
                  200,
                  HttpHeaders.of(Map.of(), (key, value) -> true),
                  new ByteArrayInputStream(
                      "{\"access_token\":\"fixture-access\",\"token_type\":\"Bearer\",\"expires_in\":90}"
                          .getBytes(StandardCharsets.UTF_8)));
            })
        .thenThrow(new EOFException("synthetic receipt lost"));
    try (AuthFixture auth = new AuthFixture(provider, List.of());
        var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var prepared = auth.service.prepareAuth(OWNER_1, PLUGIN, null);
      assertEquals(
          new PluginConfigurationRow(PLUGIN, 1L, "{}"),
          configurations.find(OWNER_1, PLUGIN).orElseThrow());
      assertTrue(authAttemptHasVerifier());
      String id = prepared.getAuthAttemptId();
      String state = oauthState(prepared.getLoginUrl());
      assertNotEquals(id, state);
      String url = callback + "?state=" + state + "&code=synthetic";
      String wrongState = "x".repeat(43);
      auth.service.acceptAuthCallback(
          PLUGIN, wrongState, callback + "?state=" + wrongState + "&code=synthetic");
      assertThrows(
          DomainException.class,
          () ->
              auth.service.completeAuth(
                  OWNER_1, PLUGIN, id, callback + "?state=" + wrongState + "&code=synthetic"));
      assertEquals(PluginAuthStatus.PENDING, auth.service.authStatus(OWNER_1, PLUGIN, id));
      verify(transport, never()).send(any(), any());
      var returned = workers.submit(() -> auth.service.acceptAuthCallback(PLUGIN, state, url));
      try {
        assertTrue(sent.await(10, TimeUnit.SECONDS));
        assertEquals(
            PluginAuthStatus.PROCESSING, auth.service.completeAuth(OWNER_1, PLUGIN, id, url));
      } finally {
        release.countDown();
      }
      returned.get(10, TimeUnit.SECONDS);
      assertEquals(PluginAuthStatus.SUCCEEDED, auth.service.authStatus(OWNER_1, PLUGIN, id));
      assertEquals(PluginAuthStatus.SUCCEEDED, auth.service.completeAuth(OWNER_1, PLUGIN, id, url));
      verify(transport, times(1)).send(any(), any());
      assertEquals(2L, configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
      var credential = credentials.find(OWNER_1, PLUGIN).orElseThrow();
      assertNull(credential.region());
      assertEquals(at(90), credential.expiresAt());
      assertNull(credential.nextRefreshAt());

      var next = auth.service.prepareAuth(OWNER_1, PLUGIN, null);
      String nextState = oauthState(next.getLoginUrl());
      String nextUrl = callback + "?state=" + nextState + "&code=next-synthetic";
      assertEquals(
          PluginAuthStatus.UNCERTAIN,
          auth.service.completeAuth(OWNER_1, PLUGIN, next.getAuthAttemptId(), nextUrl));
      auth.service.acceptAuthCallback(PLUGIN, nextState, nextUrl);
      assertEquals(
          PluginAuthStatus.UNCERTAIN,
          auth.service.authStatus(OWNER_1, PLUGIN, next.getAuthAttemptId()));
      assertEquals(PluginAuthStatus.INACTIVE, auth.service.authStatus(OWNER_1, PLUGIN, id));
      assertEquals(credential, credentials.find(OWNER_1, PLUGIN).orElseThrow());
      verify(transport, times(2)).send(any(), any());
    }
  }

  private static String oauthState(String loginUrl) {
    return List.of(URI.create(loginUrl).getRawQuery().split("&")).stream()
        .filter(part -> part.startsWith("state="))
        .findFirst()
        .orElseThrow()
        .substring(6);
  }

  /** 静态凭据不进入刷新，区域与生命周期组合由认证策略约束，跨区刷新终结被拒绝。 */
  @Test
  void credentialKindDrivesRefreshAndRegionIntegrity() {
    credentials.upsertConnected(
        OWNER_1, PLUGIN, "{\"apiKey\":\"k\"}", PluginCredentialKind.STATIC_KEY, null, null, null);
    assertTrue(credentials.claimDue(List.of(PLUGIN), LEASE, lease("static")).isEmpty());
    assertTrue(credentials.earliestRefreshAt(List.of(PLUGIN)).isEmpty());

    DataIntegrityViolationException staticWithTimes =
        assertThrows(
            DataIntegrityViolationException.class,
            () ->
                jdbc.sql("update plugin_credential set next_refresh_at = current_timestamp")
                    .update());
    assertTrue(staticWithTimes.getMessage().contains("ck_plugin_credential_auth_shape"));

    credentials.upsertConnected(
        OWNER_1,
        "valid.deep",
        "{\"token\":\"ok\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(30));
    Map<String, String> badRegions = new LinkedHashMap<>();
    badRegions.put("neg.empty", "");
    badRegions.put("neg.blank", "   ");
    badRegions.put("neg.padded", " CN ");
    badRegions.forEach(
        (badPlugin, badRegion) -> {
          DataIntegrityViolationException rejected =
              assertThrows(
                  DataIntegrityViolationException.class,
                  () ->
                      jdbc.sql(
                              "insert into plugin_credential (owner_user_id, plugin_id, payload,"
                                  + " auth_kind, region, expires_at, next_refresh_at, status)"
                                  + " values (:o, :p, '{}', 'INTERACTIVE', :r,"
                                  + " current_timestamp + interval '1 hour',"
                                  + " current_timestamp + interval '10 minutes', 'CONNECTED')")
                          .param("o", OWNER_1)
                          .param("p", badPlugin)
                          .param("r", badRegion)
                          .update());
          assertTrue(rejected.getMessage().contains("ck_plugin_credential_auth_shape"));
        });
    assertEquals(
        1,
        jdbc.sql("update plugin_credential set region = null where plugin_id = 'valid.deep'")
            .update());
    assertNull(credentials.find(OWNER_1, "valid.deep").orElseThrow().region());

    credentials.upsertConnected(
        OWNER_1,
        PLUGIN,
        "{\"token\":\"t\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        at(60),
        at(-5));
    PluginCredentialRow claimed =
        credentials.claimDue(List.of(PLUGIN), LEASE, lease("deep")).orElseThrow();
    assertFalse(
        credentials.finalizeSuccess(claimed, "{\"token\":\"x\"}", "US", at(600), at(300), NOW));
    assertTrue(
        credentials.finalizeSuccess(claimed, "{\"token\":\"new\"}", "CN", at(600), at(300), NOW));
    assertEquals(
        PluginCredentialKind.INTERACTIVE,
        credentials.find(OWNER_1, PLUGIN).orElseThrow().authKind());
  }

  @Test
  void expiredAuthAttemptCannotBeClaimedOrConsumed() {
    new TransactionTemplate(new DataSourceTransactionManager(dataSource))
        .executeWithoutResult(
            status -> {
              long version = configurations.lock(OWNER_1, PLUGIN).orElseThrow().version();
              attempts.replace(challenge(HASH_1, version), Duration.ofMinutes(10));
              expireAttempt();
              assertTrue(attempts.claim(challenge(HASH_1, version), HASH_2).isEmpty());

              attempts.replace(challenge(HASH_1, version), Duration.ofMinutes(10));
              PluginAuthAttemptRow claim =
                  attempts.claim(challenge(HASH_1, version), HASH_2).orElseThrow();
              expireAttempt();
              assertFalse(
                  attempts.finish(claim, PluginAuthStatus.SUCCEEDED, claim.configVersion()));
              assertTrue(attempts.claim(challenge(HASH_2, version), HASH_3).isEmpty());
            });
  }

  /** 事务开始更早、拿到配置锁更晚的认领仍以数据库语句时刻更新，不早于发起时间。 */
  @Test
  void claimAfterEarlierTransactionWaitsForConfigurationKeepsTimeOrder() throws Exception {
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    CountDownLatch earlierStarted = new CountDownLatch(1);
    CountDownLatch tryLock = new CountDownLatch(1);
    CountDownLatch laterReplaced = new CountDownLatch(1);
    CountDownLatch commitLater = new CountDownLatch(1);
    AtomicReference<String> earlierTimestamp = new AtomicReference<>();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var earlier =
          executor.submit(
              () ->
                  tx.execute(
                      status -> {
                        earlierTimestamp.set(
                            jdbc.sql("select transaction_timestamp()::text")
                                .query(String.class)
                                .single());
                        earlierStarted.countDown();
                        await(tryLock);
                        long version = configurations.lock(OWNER_1, PLUGIN).orElseThrow().version();
                        return attempts.claim(challenge(HASH_1, version), HASH_2);
                      }));
      var later =
          executor.submit(
              () ->
                  tx.execute(
                      status -> {
                        await(earlierStarted);
                        long version = configurations.lock(OWNER_1, PLUGIN).orElseThrow().version();
                        awaitDatabaseClockAfter(earlierTimestamp.get());
                        attempts.replace(challenge(HASH_1, version), Duration.ofMinutes(10));
                        laterReplaced.countDown();
                        await(commitLater);
                        return version;
                      }));
      try {
        assertTrue(earlierStarted.await(10, TimeUnit.SECONDS));
        assertTrue(laterReplaced.await(10, TimeUnit.SECONDS));
        tryLock.countDown();
        awaitLockWaiter();
        commitLater.countDown();
        assertTrue(later.get(20, TimeUnit.SECONDS) > 0);
        assertTrue(earlier.get(20, TimeUnit.SECONDS).isPresent());
      } finally {
        commitLater.countDown();
      }
    }
    assertTrue(
        jdbc.sql("select updated_at >= created_at from plugin_auth_attempt")
            .query(Boolean.class)
            .single());
  }

  private void awaitDatabaseClockAfter(String timestamp) {
    while (!jdbc.sql("select clock_timestamp() > ?::timestamptz + interval '2 milliseconds'")
        .param(timestamp)
        .query(Boolean.class)
        .single()) {
      Thread.onSpinWait();
    }
  }

  /** 覆盖写入用同一数据库语句时刻重写全部时间列，既有行的时间偏差不影响时间约束。 */
  @Test
  void replacedAuthAttemptKeepsItsTimeOrder() {
    attempts.replace(challenge(HASH_1, 1), Duration.ofMinutes(10));
    jdbc.sql(
            "update plugin_auth_attempt set created_at = current_timestamp + interval '1 hour',"
                + " updated_at = current_timestamp + interval '1 hour',"
                + " expires_at = current_timestamp + interval '2 hours'")
        .update();

    attempts.replace(challenge(HASH_2, 1), Duration.ofMinutes(10));

    assertTrue(
        jdbc.sql("select updated_at = created_at from plugin_auth_attempt")
            .query(Boolean.class)
            .single());
    DataIntegrityViolationException error =
        assertThrows(
            DataIntegrityViolationException.class,
            () ->
                jdbc.sql(
                        "update plugin_auth_attempt set updated_at = created_at - interval '1 second'")
                    .update());
    assertTrue(error.getMessage().contains("ck_plugin_auth_attempt_time_order"));
  }

  @Test
  void authAttemptExpiryMustBeAfterCreation() {
    attempts.replace(challenge(HASH_1, 1), Duration.ofMinutes(10));
    DataIntegrityViolationException error =
        assertThrows(
            DataIntegrityViolationException.class,
            () ->
                jdbc.sql(
                        "update plugin_auth_attempt set expires_at = created_at"
                            + " where owner_user_id = ? and plugin_id = ?")
                    .params(OWNER_1, PLUGIN)
                    .update());
    assertTrue(error.getMessage().contains("ck_plugin_auth_attempt_expiry_order"));
  }

  private void expireAttempt() {
    jdbc.sql(
            "update plugin_auth_attempt set created_at = statement_timestamp() - interval '1 hour',"
                + " updated_at = statement_timestamp() - interval '1 hour',"
                + " expires_at = statement_timestamp() - interval '1 second'"
                + " where owner_user_id = ? and plugin_id = ?")
        .params(OWNER_1, PLUGIN)
        .update();
  }

  private void awaitLockWaiter() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (jdbc.sql(
                "select count(*) from pg_stat_activity where datname = current_database()"
                    + " and state = 'active' and wait_event_type = 'Lock'")
            .query(Long.class)
            .single()
        < 1) {
      assertTrue(System.nanoTime() < deadline, "timed out waiting for lock waiter");
      Thread.onSpinWait();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for orchestration latch");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while awaiting orchestration latch", interrupted);
    }
  }

  /** 相同插件的回调句柄只认领创建它的所有者 attempt。 */
  @Test
  void authHandlesAreScopedToTheirOwner() {
    try (AuthFixture auth = new AuthFixture()) {
      when(auth.handler.completeLogin("CN", "app://owner-one", null))
          .thenReturn(
              new PluginCredentialMaterial(
                  PluginCredentialKind.INTERACTIVE, "CN", at(3600), at(60), "{\"owner\":\"one\"}"));
      when(auth.handler.completeLogin("CN", "app://owner-two", null))
          .thenReturn(
              new PluginCredentialMaterial(
                  PluginCredentialKind.INTERACTIVE, "CN", at(3600), at(60), "{\"owner\":\"two\"}"));
      String first = auth.prepare();
      String second = auth.service.prepareAuth(OWNER_2, PLUGIN, "CN").getAuthAttemptId();

      assertEquals(
          PluginAuthStatus.INACTIVE,
          auth.service.completeAuth(OWNER_2, PLUGIN, first, "app://wrong-owner"));
      verify(auth.handler, never()).completeLogin("CN", "app://wrong-owner", null);

      auth.service.completeAuth(OWNER_1, PLUGIN, first, "app://owner-one");
      auth.service.completeAuth(OWNER_2, PLUGIN, second, "app://owner-two");
      assertEquals(
          "{\"owner\":\"one\"}", credentials.find(OWNER_1, PLUGIN).orElseThrow().payloadJson());
      assertEquals(
          "{\"owner\":\"two\"}", credentials.find(OWNER_2, PLUGIN).orElseThrow().payloadJson());
      assertEquals(2L, configurations.find(OWNER_1, PLUGIN).orElseThrow().version());
      assertEquals(2L, configurations.find(OWNER_2, PLUGIN).orElseThrow().version());
      verify(auth.handler).completeLogin("CN", "app://owner-one", null);
      verify(auth.handler).completeLogin("CN", "app://owner-two", null);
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
      verify(auth.handler, never()).completeLogin("CN", "app://old", null);
      assertEquals(
          PluginAuthStatus.SUCCEEDED,
          auth.service.completeAuth(OWNER_1, PLUGIN, auth.prepare(), "app://new"));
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
      when(auth.handler.completeLogin("CN", "app://old", null))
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
                      assertEquals(
                          PluginAuthStatus.PROCESSING,
                          auth.service.completeAuth(OWNER_1, PLUGIN, oldHandle, "app://duplicate"));
                      verify(auth.handler, never()).completeLogin("CN", "app://duplicate", null);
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
          PluginAuthStatus.SUCCEEDED,
          auth.service.completeAuth(
              OWNER_1, PLUGIN, newHandle == null ? auth.prepare() : newHandle, "app://new"));
    }
  }

  private static boolean authAttemptHasVerifier() {
    return jdbc.sql(
            "select verifier is not null from plugin_auth_attempt where owner_user_id = ? and plugin_id = ?")
        .params(OWNER_1, PLUGIN)
        .query(Boolean.class)
        .single();
  }

  private static void assertInvalidAuth(
      PluginManagementService service, String handle, String callback) {
    assertEquals(
        PluginAuthStatus.INACTIVE, service.completeAuth(OWNER_1, PLUGIN, handle, callback));
  }

  private final class AuthFixture implements AutoCloseable {
    private final AuthProvider handler = mock(AuthProvider.class);
    private final PluginCredentialMaterial material =
        new PluginCredentialMaterial(
            PluginCredentialKind.INTERACTIVE, "CN", at(3600), at(60), "{}");
    private final PluginCatalogRuntime catalog;
    private final NotificationBus notifications = mock(NotificationBus.class);
    private final PluginManagementService service;

    private AuthFixture() {
      this(null, List.of("CN"));
    }

    private AuthFixture(AuthProvider provider, List<String> regions) {
      when(handler.startLogin("CN", null, null)).thenReturn("https://login.example/cn");
      when(handler.completeLogin(eq("CN"), anyString(), isNull())).thenReturn(material);
      Plugin plugin = mock(Plugin.class);
      when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN, "Fixture", "1.0"));
      when(plugin.authenticationSpec())
          .thenReturn(new Interactive(regions, provider == null ? handler : provider));

      when(plugin.configurationSchema()).thenReturn(TestPluginFixtures.EMPTY_SCHEMA);
      PluginRegistry registry = new PluginRegistry(List.of(plugin));
      PluginContextFactory contexts = mock(PluginContextFactory.class);
      catalog =
          new PluginCatalogRuntime(
              registry,
              configurations,
              contexts::create,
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
              contexts,
              new DataSourceTransactionManager(dataSource),
              notifications);
      service =
          new PluginManagementService(
              registry,
              catalog,
              configurations,
              credentials,
              writes,
              mock(PluginHttpClient.class),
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
