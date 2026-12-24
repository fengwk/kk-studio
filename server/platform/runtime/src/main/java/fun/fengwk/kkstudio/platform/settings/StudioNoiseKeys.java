package fun.fengwk.kkstudio.platform.settings;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.KeyAgreement;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Studio 的 Noise 静态 X25519 密钥，集群各节点共用。
 *
 * <p>私钥原始 32 字节存于 {@code system_setting.mux_static_key}。首次使用时若为空，在独立事务里以 {@code mux_static_key is
 * null} 条件写入随机私钥，再回读权威值：并发初始化只有一份生效，调用方事务回滚也不会让缓存与库分叉。私钥不经设置 API、配置同步或日志暴露； 轮换后全部 Daemon 须重新绑定。
 */
@Component
public class StudioNoiseKeys {

  private static final int KEY_BYTES = 32;
  private static final BigInteger BASE_POINT = BigInteger.valueOf(9);

  private final JdbcClient jdbcClient;
  private final TransactionTemplate transaction;
  private final SecureRandom random = new SecureRandom();
  private final ReentrantLock lock = new ReentrantLock();
  private volatile KeyPair keys;

  public StudioNoiseKeys(JdbcClient jdbcClient, PlatformTransactionManager transactionManager) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Noise 响应方使用的静态私钥。 */
  public PrivateKey privateKey() {
    return keys().privateKey();
  }

  /** 绑定时交给 Daemon 锚定的静态公钥（32 字节）。 */
  public byte[] publicKey() {
    return keys().publicKey().clone();
  }

  private KeyPair keys() {
    KeyPair current = keys;
    if (current == null) {
      lock.lock();
      try {
        current = keys;
        if (current == null) {
          current = load();
          keys = current;
        }
      } finally {
        lock.unlock();
      }
    }
    return current;
  }

  private KeyPair load() {
    byte[] raw =
        transaction.execute(
            status -> {
              byte[] candidate = new byte[KEY_BYTES];
              random.nextBytes(candidate);
              jdbcClient
                  .sql(
                      "update system_setting set updated_at = current_timestamp, mux_static_key = :key"
                          + " where id = 1 and mux_static_key is null")
                  .param("key", candidate)
                  .update();
              return jdbcClient
                  .sql("select mux_static_key from system_setting where id = 1")
                  .query(byte[].class)
                  .optional()
                  .orElse(null);
            });
    if (raw == null || raw.length != KEY_BYTES) {
      throw new IllegalStateException("system_setting.mux_static_key is unavailable");
    }
    try {
      KeyFactory factory = KeyFactory.getInstance("X25519");
      PrivateKey privateKey =
          factory.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, raw));
      // X25519(k, 9) is the RFC 7748 public key, encoded exactly as Noise transmits it.
      KeyAgreement agreement = KeyAgreement.getInstance("X25519");
      agreement.init(privateKey);
      agreement.doPhase(
          factory.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, BASE_POINT)),
          true);
      return new KeyPair(privateKey, agreement.generateSecret());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Invalid Studio Noise static key", e);
    }
  }

  private record KeyPair(PrivateKey privateKey, byte[] publicKey) {}
}
