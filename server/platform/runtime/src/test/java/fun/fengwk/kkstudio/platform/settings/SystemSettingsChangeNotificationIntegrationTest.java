package fun.fengwk.kkstudio.platform.settings;

import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.newConnection;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncSystemSettingsSync;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * System settings 生产写入口的事务内 {@code system_settings_changed} 通知验证。
 *
 * <p>意图：{@code SystemSettingsRepository} 的成功 CAS 与通知共用同一事务 Connection，提交后投递写后权威 {@code version}
 * 的十进制字符串；未提交不可见、回滚静默、陈旧 CAS 静默、无事务调用在写行前拒绝。{@code SystemSettingsService} 的提交后快照刷新与本通知并存。
 */
class SystemSettingsChangeNotificationIntegrationTest extends PostgresSpringTestSupport {

  private static final String SELECT_VERSION = "select version from system_setting where id = 1";

  @Autowired private ConfigSyncSystemSettingsSync sync;
  @Autowired private SystemSettingsService systemSettingsService;
  @Autowired private SystemSettingsRepository systemSettingsRepository;
  @Autowired private SystemSettingsSnapshot systemSettingsSnapshot;
  @Autowired private SystemSettingsChangeNotifier notifier;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void repeatedAdminImportAndSavePreserveRecordAndStaySilent() throws Exception {
    var admin = new StudioPrincipal(1L, StudioRole.ADMIN);
    String yaml = sync.exportYaml(admin).getYaml();
    var change = updateFrom(systemSettingsService.get(), 0L);
    change.getBackendNetwork().setProxyUrl("http://proxy:3128");
    change.getAiRuntime().setRetryMaxRetries(9);
    systemSettingsService.update(change);

    try (Connection listener = newConnection();
        Statement statement = listener.createStatement()) {
      statement.execute("listen " + SystemSettingsChangeNotifier.TOPIC);
      PGConnection pg = listener.unwrap(PGConnection.class);
      assertEquals(2L, sync.importYaml(admin, yaml).getVersion());
      assertNotification(pg, "2");
      var imported = systemSettingsRepository.get();
      assertEquals("http://proxy:3128", imported.settings().backendNetwork().proxyUrl());
      var snapshot = systemSettingsSnapshot.get();

      assertEquals(2L, sync.importYaml(admin, yaml).getVersion());
      var save = updateFrom(systemSettingsService.get(), 2L);
      var result = systemSettingsService.update(save);
      assertEquals(2L, result.getVersion());
      assertEquals(imported.updatedAt(), result.getUpdatedAt());
      assertEquals(imported, systemSettingsRepository.get());
      assertSame(snapshot, systemSettingsSnapshot.get());
      assertNoNotification(pg);
    }
  }

  @Test
  void unchangedSaveWaitsForConcurrentWriterAndRejectsStaleVersion() throws Exception {
    var unchanged = updateFrom(systemSettingsService.get(), 0L);
    var change = updateFrom(systemSettingsService.get(), 0L);
    change.getAiRuntime().setRetryMaxRetries(9);
    try (var executor = Executors.newSingleThreadExecutor()) {
      Future<DomainException> loser =
          new TransactionTemplate(transactionManager)
              .execute(
                  status -> {
                    systemSettingsService.update(change);
                    var pending =
                        executor.submit(
                            () ->
                                assertThrows(
                                    DomainException.class,
                                    () -> systemSettingsService.update(unchanged)));
                    await()
                        .pollInSameThread()
                        .atMost(5, TimeUnit.SECONDS)
                        .until(
                            () ->
                                jdbcTemplate.queryForObject(
                                    "select exists (select 1 from pg_stat_activity where"
                                        + " pg_backend_pid() = any(pg_blocking_pids(pid)))",
                                    Boolean.class));
                    return pending;
                  });
      DomainException conflict = loser.get(5, TimeUnit.SECONDS);
      assertEquals(DomainErrorCode.VERSION_CONFLICT, conflict.code());
      assertEquals(1L, conflict.actualVersion());
      assertEquals(1L, currentVersion());
    }
  }

  /** 提交的 CAS 推进 version 并投递一次；同一事务未提交前对其它连接不可见。 */
  @Test
  void committedCasNotifiesWithDecimalVersionAndUncommittedIsInvisible() throws Exception {
    try (Connection listener = newConnection();
        Statement statement = listener.createStatement()) {
      statement.execute("listen " + SystemSettingsChangeNotifier.TOPIC);
      PGConnection pg = listener.unwrap(PGConnection.class);
      TransactionTemplate tx = new TransactionTemplate(transactionManager);

      tx.executeWithoutResult(
          status -> {
            SystemSettingsRepository.SystemSettingsRecord current = systemSettingsRepository.get();
            assertTrue(
                systemSettingsRepository.update(withToolBusyRetry(6_000L), current.version()));
            assertNoNotification(pg);
          });

      assertNotification(pg, "1");
      assertNoNotification(pg);
      assertEquals(1L, currentVersion());
    }
  }

  /** 回滚的 CAS 绝不投递，权威 version 与配置保持不变。 */
  @Test
  void rolledBackCasIsSilent() throws Exception {
    try (Connection listener = newConnection();
        Statement statement = listener.createStatement()) {
      statement.execute("listen " + SystemSettingsChangeNotifier.TOPIC);
      PGConnection pg = listener.unwrap(PGConnection.class);
      TransactionTemplate tx = new TransactionTemplate(transactionManager);

      tx.executeWithoutResult(
          status -> {
            SystemSettingsRepository.SystemSettingsRecord current = systemSettingsRepository.get();
            assertTrue(
                systemSettingsRepository.update(withToolBusyRetry(6_000L), current.version()));
            status.setRollbackOnly();
          });

      assertNoNotification(pg);
      assertEquals(0L, currentVersion());
      assertEquals(
          5_000L, systemSettingsRepository.get().settings().tool().modelGatewayBusyRetryMillis());
    }
  }

  /** 陈旧 CAS 影响 0 行静默：version 未推进，没有通知。 */
  @Test
  void staleRepositoryCasIsSilent() throws Exception {
    try (Connection listener = newConnection();
        Statement statement = listener.createStatement()) {
      statement.execute("listen " + SystemSettingsChangeNotifier.TOPIC);
      PGConnection pg = listener.unwrap(PGConnection.class);
      TransactionTemplate tx = new TransactionTemplate(transactionManager);

      tx.executeWithoutResult(
          status -> assertFalse(systemSettingsRepository.update(withToolBusyRetry(6_000L), 5L)));

      assertNoNotification(pg);
      assertEquals(0L, currentVersion());
    }
  }

  /** 生产服务 PUT：通知落在其事务内；回滚既不投递也不刷新本节点快照，提交则同时投递并刷新。 */
  @Test
  void serviceUpdatePublishesInTransactionAndRollbackIsSilent() throws Exception {
    SystemSettingsDTO before = systemSettingsService.get();
    int beforeRetries = systemSettingsSnapshot.get().aiRuntime().retryMaxRetries();
    int changedRetries = beforeRetries == 9 ? 8 : 9;

    try (Connection listener = newConnection();
        Statement statement = listener.createStatement()) {
      statement.execute("listen " + SystemSettingsChangeNotifier.TOPIC);
      PGConnection pg = listener.unwrap(PGConnection.class);
      TransactionTemplate tx = new TransactionTemplate(transactionManager);

      SystemSettings snapshotOnEntry = systemSettingsSnapshot.get();
      tx.executeWithoutResult(
          status -> {
            SystemSettingsUpdateDTO update = updateFrom(before, 0L);
            update.getAiRuntime().setRetryMaxRetries(changedRetries);
            systemSettingsService.update(update);
            status.setRollbackOnly();
          });

      // 回滚：无通知，且 afterCommit 未触发，本节点快照与权威 version 都不变。
      assertNoNotification(pg);
      assertEquals(0L, currentVersion());
      assertSame(snapshotOnEntry, systemSettingsSnapshot.get());
      assertNotEquals(changedRetries, systemSettingsSnapshot.get().aiRuntime().retryMaxRetries());

      SystemSettingsUpdateDTO committed = updateFrom(before, 0L);
      committed.getAiRuntime().setRetryMaxRetries(changedRetries);
      systemSettingsService.update(committed);

      assertNotification(pg, "1");
      assertNoNotification(pg);
      assertEquals(1L, currentVersion());
      assertEquals(changedRetries, systemSettingsSnapshot.get().aiRuntime().retryMaxRetries());
    }
  }

  /** 无事务直接调用仓储 CAS：在执行 SQL 前拒绝，version 与配置原样不变，listener 静默。 */
  @Test
  void repositoryCasWithoutTransactionIsRejectedBeforeAnyWrite() throws Exception {
    long versionBefore = currentVersion();
    try (Connection listener = newConnection();
        Statement statement = listener.createStatement()) {
      statement.execute("listen " + SystemSettingsChangeNotifier.TOPIC);
      PGConnection pg = listener.unwrap(PGConnection.class);

      assertThrows(
          IllegalStateException.class,
          () -> systemSettingsRepository.update(withToolBusyRetry(6_000L), versionBefore));

      assertEquals(versionBefore, currentVersion());
      assertEquals(
          5_000L, systemSettingsRepository.get().settings().tool().modelGatewayBusyRetryMillis());
      assertNoNotification(pg);
    }
  }

  /** 未开启真实事务直接发布必须拒绝。 */
  @Test
  void notificationRequiresActiveTransaction() {
    assertThrows(IllegalStateException.class, () -> notifier.versionChanged(1L));
  }

  private long currentVersion() {
    Long version = jdbcTemplate.queryForObject(SELECT_VERSION, Long.class);
    if (version == null) {
      throw new AssertionError("system_setting seed row must exist");
    }
    return version;
  }

  private static void assertNotification(PGConnection pg, String expectedPayload) {
    List<PGNotification> notifications = drain(pg, 2000);
    assertEquals(1, notifications.size());
    assertEquals(SystemSettingsChangeNotifier.TOPIC, notifications.get(0).getName());
    assertEquals(expectedPayload, notifications.get(0).getParameter());
  }

  private static void assertNoNotification(PGConnection pg) {
    assertTrue(drain(pg, 200).isEmpty());
  }

  private static List<PGNotification> drain(PGConnection pg, int timeoutMillis) {
    try {
      PGNotification[] notifications = pg.getNotifications(timeoutMillis);
      return notifications == null ? List.of() : List.of(notifications);
    } catch (SQLException error) {
      throw new AssertionError("cannot read PostgreSQL notifications", error);
    }
  }

  private static SystemSettings withToolBusyRetry(long busyRetryMillis) {
    SystemSettings.Tool base = SystemSettingsTestFixture.DEFAULT.tool();
    return new SystemSettings(
        new SystemSettings.Tool(
            base.permission(),
            base.maxOutputMib(),
            busyRetryMillis,
            base.toolGatewayOverloadRetryMillis()),
        SystemSettingsTestFixture.DEFAULT.aiRuntime(),
        SystemSettingsTestFixture.DEFAULT.environment(),
        SystemSettingsTestFixture.DEFAULT.backendNetwork(),
        SystemSettingsTestFixture.DEFAULT.storageMedia(),
        SystemSettingsTestFixture.DEFAULT.mux(),
        SystemSettingsTestFixture.DEFAULT.advanced());
  }

  private static SystemSettingsUpdateDTO updateFrom(
      SystemSettingsDTO current, Long expectedVersion) {
    SystemSettingsUpdateDTO update = new SystemSettingsUpdateDTO();
    update.setExpectedVersion(expectedVersion);
    update.setTool(current.getTool());
    update.setAiRuntime(current.getAiRuntime());
    update.setEnvironment(current.getEnvironment());
    update.setBackendNetwork(current.getBackendNetwork());
    update.setStorageMedia(current.getStorageMedia());
    update.setMux(current.getMux());
    update.setAdvanced(current.getAdvanced());
    return update;
  }
}
