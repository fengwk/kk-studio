package fun.fengwk.kkstudio.platform.settings;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import javax.crypto.KeyAgreement;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;

/**
 * Studio 的 Noise 静态 X25519 密钥，集群各节点共用。
 *
 * <p>私钥原始 32 字节存于 {@code system_setting.mux_static_key}，启动时加载一次，使用时不再访问数据库。库中为空时以 {@code
 * mux_static_key is null} 条件写入随机私钥，再回读权威值：多个节点同时首次启动也只有一份生效。私钥不经设置 API、配置同步或日志暴露；轮换后须重启各节点并重新绑定全部
 * Daemon。
 */
@Component
public class StudioNoiseKeys {

  private static final int KEY_BYTES = 32;
  private static final BigInteger BASE_POINT = BigInteger.valueOf(9);

  private final PrivateKey privateKey;
  private final byte[] publicKey;

  public StudioNoiseKeys(JdbcClient jdbcClient) {
    byte[] candidate = new byte[KEY_BYTES];
    new SecureRandom().nextBytes(candidate);
    jdbcClient
        .sql(
            "update system_setting set updated_at = current_timestamp, mux_static_key = :key"
                + " where id = 1 and mux_static_key is null")
        .param("key", candidate)
        .update();
    byte[] stored =
        jdbcClient
            .sql("select mux_static_key from system_setting where id = 1")
            .query(byte[].class)
            .single();
    try {
      KeyFactory factory = KeyFactory.getInstance("X25519");
      privateKey =
          factory.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, stored));
      // X25519(k, 9) is the RFC 7748 public key, encoded exactly as Noise transmits it.
      KeyAgreement agreement = KeyAgreement.getInstance("X25519");
      agreement.init(privateKey);
      agreement.doPhase(
          factory.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, BASE_POINT)),
          true);
      publicKey = agreement.generateSecret();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Invalid Studio Noise static key", e);
    }
  }

  /** Noise 响应方使用的静态私钥。 */
  public PrivateKey privateKey() {
    return privateKey;
  }

  /** 绑定时交给 Daemon 锚定的静态公钥（32 字节）。 */
  public byte[] publicKey() {
    return publicKey.clone();
  }
}
