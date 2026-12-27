package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 每个所有者的每个 Plugin 至多一个 attempt；写入均由调用方先在同一事务锁定配置行。 */
@Repository
public class PluginAuthAttemptRepository {

  private static final RowMapper<PluginAuthAttemptRow> ROW_MAPPER =
      (rs, row) ->
          new PluginAuthAttemptRow(
              rs.getObject("owner_user_id", UUID.class),
              rs.getString("plugin_id"),
              PluginAuthAttemptStage.valueOf(rs.getString("stage")),
              rs.getString("nonce_hash"),
              rs.getString("claim_hash"),
              rs.getLong("config_version"),
              rs.getString("region"));

  private final JdbcClient jdbc;

  public PluginAuthAttemptRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** 写入新的 CHALLENGE attempt（清空旧 claim_hash），同一所有者同一 Plugin 的旧 attempt 与旧认领立即失效；时间全部取自数据库时钟。 */
  public void replace(PluginAuthAttemptRow attempt, Duration ttl) {
    Objects.requireNonNull(attempt, "attempt");
    Objects.requireNonNull(ttl, "ttl");
    if (attempt.stage() != PluginAuthAttemptStage.CHALLENGE) {
      throw new IllegalArgumentException("only a CHALLENGE attempt can be stored");
    }
    if (ttl.isZero() || ttl.isNegative()) {
      throw new IllegalArgumentException("ttl must be positive");
    }
    jdbc.sql(
            """
            insert into plugin_auth_attempt (
                owner_user_id, plugin_id, stage, nonce_hash, claim_hash, config_version, region,
                expires_at, created_at, updated_at)
            values (:ownerUserId, :pluginId, 'CHALLENGE', :nonceHash, null, :configVersion, :region,
                statement_timestamp() + make_interval(secs => :ttlSeconds),
                statement_timestamp(), statement_timestamp())
            on conflict (owner_user_id, plugin_id) do update
            set stage = 'CHALLENGE', nonce_hash = excluded.nonce_hash, claim_hash = null,
                config_version = excluded.config_version,
                region = excluded.region, expires_at = excluded.expires_at,
                created_at = excluded.created_at, updated_at = excluded.updated_at
            """)
        .param("ownerUserId", attempt.ownerUserId())
        .param("pluginId", attempt.pluginId())
        .param("nonceHash", attempt.nonceHash())
        .param("configVersion", attempt.configVersion())
        .param("region", attempt.region())
        .param("ttlSeconds", ttl.toMillis() / 1000.0)
        .update();
  }

  /** 仅把 CHALLENGE 阶段且未过期、配置版本匹配的公开 nonce 摘要一次性原子推进到 CLAIMED 并绑定内部 claimHash。 */
  public Optional<PluginAuthAttemptRow> claim(
      UUID ownerUserId, String pluginId, String nonceHash, String claimHash, long currentVersion) {
    return jdbc.sql(
            """
            update plugin_auth_attempt
            set stage = 'CLAIMED', claim_hash = :claimHash, updated_at = statement_timestamp()
            where owner_user_id = :ownerUserId and plugin_id = :pluginId
              and stage = 'CHALLENGE' and nonce_hash = :nonceHash
              and config_version = :configVersion
              and expires_at > statement_timestamp()
            returning *
            """)
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .param("nonceHash", nonceHash)
        .param("claimHash", claimHash)
        .param("configVersion", currentVersion)
        .query(ROW_MAPPER)
        .optional();
  }

  /** 仅消费本次所有者、Plugin 匹配、处于 CLAIMED 阶段且 claimHash 与配置版本一致并未过期的行；消费即删除。 */
  public boolean consumeClaim(PluginAuthAttemptRow claim) {
    Objects.requireNonNull(claim, "claim");
    if (claim.stage() != PluginAuthAttemptStage.CLAIMED) {
      return false;
    }
    return jdbc.sql(
                """
                delete from plugin_auth_attempt
                where owner_user_id = :ownerUserId and plugin_id = :pluginId
                  and stage = 'CLAIMED' and claim_hash = :claimHash
                  and config_version = :configVersion
                  and expires_at > statement_timestamp()
                """)
            .param("ownerUserId", claim.ownerUserId())
            .param("pluginId", claim.pluginId())
            .param("claimHash", claim.claimHash())
            .param("configVersion", claim.configVersion())
            .update()
        == 1;
  }

  public void delete(UUID ownerUserId, String pluginId) {
    jdbc.sql(
            "delete from plugin_auth_attempt where owner_user_id = :ownerUserId and plugin_id = :pluginId")
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .update();
  }
}
