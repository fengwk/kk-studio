package fun.fengwk.kkstudio.platform.settings;

import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.POSTGRES;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.sql.Connection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Studio Noise 静态密钥的生成、集群共享与持久化。 */
class StudioNoiseKeysIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private JdbcClient jdbcClient;

  /** 多个节点同时首次启动时只有一份私钥生效，各节点得到同一公钥，之后启动的节点也读到它。 */
  @Test
  void concurrentFirstStartConvergesOnOneStoredKey() throws Exception {
    int nodes = 4;
    List<Callable<byte[]>> starts =
        Collections.nCopies(nodes, () -> new StudioNoiseKeys(jdbcClient).publicKey());
    try (ExecutorService pool = Executors.newFixedThreadPool(nodes)) {
      List<Future<byte[]>> keys = pool.invokeAll(starts);
      byte[] first = keys.getFirst().get();
      for (Future<byte[]> key : keys) {
        assertArrayEquals(first, key.get());
      }
      byte[] stored = storedKey();
      assertNotNull(stored);
      assertEquals(32, stored.length);
      assertArrayEquals(new StudioNoiseKeys(jdbcClient).publicKey(), first);
      assertArrayEquals(stored, storedKey());
    }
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
        .sql("select mux_static_key from system_setting where id = 1")
        .query(byte[].class)
        .single();
  }
}
