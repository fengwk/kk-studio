package fun.fengwk.kkstudio.platform.settings;

import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.POSTGRES;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.sql.Connection;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Studio Noise 静态密钥的生成、集群共享、与 system_setting 隔离的持久化。 */
class StudioNoiseKeysIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private JdbcClient jdbcClient;
  @Autowired private SystemSettingsRepository settingsRepository;
  @Autowired private PlatformTransactionManager transactionManager;

  /** 多个节点同时首次启动时只有一份私钥生效，各节点得到同一公钥，之后启动的节点也读到它。 */
  @Test
  void concurrentFirstStartConvergesOnOneStoredKey() throws Exception {
    int nodes = 8;
    List<Callable<StudioNoiseKeys>> starts =
        Collections.nCopies(nodes, () -> new StudioNoiseKeys(jdbcClient));
    try (ExecutorService pool = Executors.newFixedThreadPool(nodes)) {
      List<Future<StudioNoiseKeys>> keys = pool.invokeAll(starts);
      var identity = keys.getFirst().get();
      assertNotNull(identity.deploymentId());
      byte[] first = identity.publicKey();
      for (Future<StudioNoiseKeys> key : keys) {
        assertArrayEquals(first, key.get().publicKey());
        assertEquals(identity.deploymentId(), key.get().deploymentId());
      }
      byte[] stored = storedKey();
      assertNotNull(stored);
      assertEquals(32, stored.length);
      var restart = new StudioNoiseKeys(jdbcClient);
      assertArrayEquals(restart.publicKey(), first);
      assertEquals(identity.deploymentId(), restart.deploymentId());
      assertArrayEquals(stored, storedKey());
      assertEquals(
          1L, jdbcClient.sql("select count(*) from system_identity").query(Long.class).single());
    }
  }

  /** 修改设置版本、CAS 配置或重建 system_setting 行都不改动独立身份及其写入时间。 */
  @Test
  void settingsUpdatesAndResetsDoNotTouchIdentity() {
    StudioNoiseKeys first = new StudioNoiseKeys(jdbcClient);
    byte[] storedBefore = storedKey();
    Timestamp identityCreatedAt =
        jdbcClient
            .sql("select created_at from system_identity where id = 1")
            .query(Timestamp.class)
            .single();
    long settingsVersion = settingsRepository.findVersion().orElseThrow();

    SystemSettings defaults = SystemSettingsTestFixture.DEFAULT;
    SystemSettings modified =
        new SystemSettings(
            defaults.tool(),
            defaults.aiRuntime(),
            defaults.environment(),
            defaults.backendNetwork(),
            defaults.storageMedia(),
            new SystemSettings.Mux(List.of("stun:stun.example.com:3478"), 12345),
            defaults.advanced());
    Boolean updated =
        new TransactionTemplate(transactionManager)
            .execute(status -> settingsRepository.update(modified, settingsVersion));
    assertEquals(Boolean.TRUE, updated);

    assertArrayEquals(storedBefore, storedKey());
    assertArrayEquals(first.publicKey(), new StudioNoiseKeys(jdbcClient).publicKey());
    assertEquals(
        identityCreatedAt,
        jdbcClient
            .sql("select created_at from system_identity where id = 1")
            .query(Timestamp.class)
            .single());

    String baselineConfig =
        jdbcClient
            .sql("select config::text from system_setting where id = 1")
            .query(String.class)
            .single();
    jdbcClient.sql("delete from system_setting where id = 1").update();
    jdbcClient
        .sql("insert into system_setting (id, config) values (1, cast(:config as jsonb))")
        .param("config", baselineConfig)
        .update();

    assertArrayEquals(storedBefore, storedKey());
    assertEquals(
        1L,
        jdbcClient
            .sql("select count(*) from system_identity where mux_static_key = :key")
            .param("key", storedBefore)
            .query(Long.class)
            .single());
  }

  /** 绑定事务已占满连接池时仍能取得密钥：使用密钥不访问数据库。 */
  @Test
  void keyUseNeedsNoDatabaseConnection() throws Exception {
    try (HikariDataSource pool = new HikariDataSource()) {
      pool.setJdbcUrl(POSTGRES.getJdbcUrl());
      pool.setUsername(POSTGRES.getUsername());
      pool.setPassword(POSTGRES.getPassword());
      pool.setMaximumPoolSize(1);
      pool.setConnectionTimeout(1000);
      StudioNoiseKeys keys = new StudioNoiseKeys(JdbcClient.create(pool));
      try (Connection ignored = pool.getConnection()) {
        assertEquals(32, keys.publicKey().length);
        assertNotNull(keys.privateKey());
      }
    }
  }

  private byte[] storedKey() {
    return jdbcClient
        .sql("select mux_static_key from system_identity where id = 1")
        .query(byte[].class)
        .single();
  }
}
