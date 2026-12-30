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
import java.util.UUID;

/**
 * Studio 的 Noise 静态 X25519 密钥，集群各节点共用。
 *
 * <p>私钥原始 32 字节独立存于 {@code system_identity.mux_static_key}，启动时加载一次，使用时不再访问数据库。首次启动以 {@code on
 * conflict do nothing} 写入随机私钥再回读权威值：多个节点同时首次启动也只有一份生效，且写入不受设置版本 CAS 约束。身份表独立于 {@code
 * system_setting}，设置修改、重置与配置导出/导入均不读写本表，私钥不经 HTTP 设置 API、配置导出或日志暴露；轮换后须重启各节点并重新绑定全部 Daemon。
 */
@Component
public class StudioNoiseKeys {

  private static final int KEY_BYTES = 32;
  private static final BigInteger BASE_POINT = BigInteger.valueOf(9);

  private final UUID deploymentId;
  private final PrivateKey privateKey;
  private final byte[] publicKey;

  public StudioNoiseKeys(JdbcClient jdbcClient) {
    byte[] candidate = new byte[KEY_BYTES];
    new SecureRandom().nextBytes(candidate);
    jdbcClient
        .sql(
            "insert into system_identity (id, mux_static_key) values (1, :key)"
                + " on conflict (id) do nothing")
        .param("key", candidate)
        .update();
    record Identity(UUID deployment, byte[] key) {}
    Identity identity =
        jdbcClient
            .sql("select deployment_id, mux_static_key from system_identity where id = 1")
            .query((rs, row) -> new Identity(rs.getObject(1, UUID.class), rs.getBytes(2)))
            .single();
    deploymentId = identity.deployment();
    try {
      KeyFactory factory = KeyFactory.getInstance("X25519");
      privateKey =
          factory.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, identity.key()));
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

  /** 非秘密的部署作用域。与节点、注册代次、用户及访问凭据无关。 */
  public UUID deploymentId() {
    return deploymentId;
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
