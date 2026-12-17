package fun.fengwk.kkstudio.platform.settings;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Studio Noise 静态密钥的生成、集群共享与持久化。 */
class StudioNoiseKeysIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private JdbcClient jdbcClient;
  @Autowired private PlatformTransactionManager transactionManager;

  /** 多个节点同时首次使用时只有一份私钥生效，各节点得到同一公钥，且公钥由库中私钥导出。 */
  @Test
  void concurrentFirstUseConvergesOnOneStoredKey() throws Exception {
    List<StudioNoiseKeys> nodes =
        List.of(
            new StudioNoiseKeys(jdbcClient, transactionManager),
            new StudioNoiseKeys(jdbcClient, transactionManager),
            new StudioNoiseKeys(jdbcClient, transactionManager),
            new StudioNoiseKeys(jdbcClient, transactionManager));
    List<Callable<byte[]>> calls =
        nodes.stream().<Callable<byte[]>>map(node -> node::publicKey).toList();
    try (ExecutorService pool = Executors.newFixedThreadPool(nodes.size())) {
      List<Future<byte[]>> keys = pool.invokeAll(calls);
      byte[] first = keys.getFirst().get();
      for (Future<byte[]> key : keys) {
        assertArrayEquals(first, key.get());
      }
      byte[] stored = storedKey();
      assertNotNull(stored);
      assertEquals(32, stored.length);
      assertArrayEquals(MuxSession.noisePublicKey(nodes.getFirst().privateKey()), first);
    }
  }

  /** 调用方事务回滚不撤销已生成的密钥：之后的新实例读到同一公钥。 */
  @Test
  void generatedKeySurvivesCallerRollback() {
    StudioNoiseKeys keys = new StudioNoiseKeys(jdbcClient, transactionManager);
    byte[] generated =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  byte[] key = keys.publicKey();
                  status.setRollbackOnly();
                  return key;
                });
    assertArrayEquals(generated, new StudioNoiseKeys(jdbcClient, transactionManager).publicKey());
  }

  private byte[] storedKey() {
    return jdbcClient
        .sql("select mux_static_key from system_setting where id = 1")
        .query(byte[].class)
        .single();
  }
}
