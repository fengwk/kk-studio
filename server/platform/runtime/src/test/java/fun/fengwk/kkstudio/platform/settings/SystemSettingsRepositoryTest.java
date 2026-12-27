package fun.fengwk.kkstudio.platform.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** System settings 仓库契约：baseline 默认行可读，CAS 更新恰好一个版本赢家，并发更新恰好一个成功。 */
public class SystemSettingsRepositoryTest extends PostgresSpringTestSupport {

  @Autowired private SystemSettingsRepository systemSettingsRepository;
  @Autowired private SystemSettingsCodec systemSettingsCodec;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcClient jdbcClient;

  @Test
  public void baselineRowDecodesToDefaultsWithVersionZero() {
    SystemSettingsRepository.SystemSettingsRecord record = systemSettingsRepository.get();
    assertNotNull(record);
    assertEquals(SystemSettingsTestFixture.DEFAULT, record.settings());
    assertEquals(0L, record.version());
    assertNotNull(record.createdAt());
    assertNotNull(record.updatedAt());
  }

  @Test
  public void baselineRowConfigIsExactCanonicalJson() {
    // V1 直接定义当前最终结构，baseline 行必须等于当前 canonical 默认。
    // PostgreSQL jsonb 文本会插入空格，因此用 decode 比对语义。
    String stored =
        jdbcClient
            .sql("select config::text from system_setting where id = 1")
            .query(String.class)
            .single();
    assertFalse(
        stored.contains("\"maxMessageBytes\""),
        "V1 baseline must not persist environment.maxMessageBytes");
    assertEquals(systemSettingsCodec.decode(stored), SystemSettingsTestFixture.DEFAULT);
    assertFalse(
        systemSettingsCodec.encode(SystemSettingsTestFixture.DEFAULT).contains("maxMessageBytes"),
        "canonical defaults must not persist environment.maxMessageBytes");
  }

  @Test
  public void casUpdatePersistsCanonicalConfigAndBumpsVersion() {
    SystemSettings modified = withToolBusyRetry(6_000L);
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    Boolean firstCas = transaction.execute(status -> systemSettingsRepository.update(modified, 0L));
    assertTrue(firstCas);
    SystemSettingsRepository.SystemSettingsRecord updated = systemSettingsRepository.get();
    assertEquals(1L, updated.version());
    assertEquals(modified, updated.settings());
    assertEquals(
        6_000L,
        updated.settings().tool().modelGatewayBusyRetryMillis(),
        "tool gateway busy retry must be persisted");

    Boolean staleCas = transaction.execute(status -> systemSettingsRepository.update(modified, 0L));
    assertFalse(staleCas, "stale version must lose CAS");
    Boolean repeated = transaction.execute(status -> systemSettingsRepository.update(modified, 1L));
    assertTrue(repeated);
    assertEquals(updated, systemSettingsRepository.get());
    Boolean secondCas =
        transaction.execute(
            status -> systemSettingsRepository.update(withToolBusyRetry(7_000L), 1L));
    assertTrue(secondCas);
    assertEquals(2L, systemSettingsRepository.get().version());
  }

  @Test
  public void concurrentCasAllowsExactlyOneWinner() throws Exception {
    SystemSettings first = withToolBusyRetry(6_000L);
    SystemSettings second =
        withPermission(Map.of("write", List.of(new PermissionRule("*", PermissionAction.DENY))));

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    try {
      Future<Boolean> firstResult =
          executor.submit(
              () -> {
                ready.countDown();
                start.await();
                return transaction.execute(status -> systemSettingsRepository.update(first, 0L));
              });
      Future<Boolean> secondResult =
          executor.submit(
              () -> {
                ready.countDown();
                start.await();
                return transaction.execute(status -> systemSettingsRepository.update(second, 0L));
              });
      assertTrue(ready.await(5, TimeUnit.SECONDS));
      start.countDown();

      int winners = (firstResult.get() ? 1 : 0) + (secondResult.get() ? 1 : 0);
      assertEquals(1, winners, "exactly one concurrent CAS update must win");
      SystemSettingsRepository.SystemSettingsRecord reread = systemSettingsRepository.get();
      assertEquals(1L, reread.version());
      assertTrue(
          reread.settings().tool().modelGatewayBusyRetryMillis() == 6_000L
              || PermissionAction.DENY
                  == reread.settings().tool().permission().get("write").get(0).action(),
          "winner's config must be persisted");
    } finally {
      executor.shutdownNow();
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

  private static SystemSettings withPermission(Map<String, List<PermissionRule>> permission) {
    Map<String, List<PermissionRule>> merged =
        new LinkedHashMap<>(SystemSettingsTestFixture.DEFAULT.tool().permission());
    merged.putAll(permission);
    SystemSettings.Tool base = SystemSettingsTestFixture.DEFAULT.tool();
    return new SystemSettings(
        new SystemSettings.Tool(
            merged,
            base.maxOutputMib(),
            base.modelGatewayBusyRetryMillis(),
            base.toolGatewayOverloadRetryMillis()),
        SystemSettingsTestFixture.DEFAULT.aiRuntime(),
        SystemSettingsTestFixture.DEFAULT.environment(),
        SystemSettingsTestFixture.DEFAULT.backendNetwork(),
        SystemSettingsTestFixture.DEFAULT.storageMedia(),
        SystemSettingsTestFixture.DEFAULT.mux(),
        SystemSettingsTestFixture.DEFAULT.advanced());
  }
}
