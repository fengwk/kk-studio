package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes.toInstant;
import static fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes.toOffsetDateTime;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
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
              rs.getString("nonce_hash"),
              rs.getLong("config_version"),
              rs.getString("region"),
              toInstant(rs.getObject("expires_at", OffsetDateTime.class)));

  private final JdbcClient jdbc;

  public PluginAuthAttemptRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** 写入新的 attempt，同一所有者同一 Plugin 的旧 attempt 立即失效；发起与过期使用同一应用时钟。 */
  public void replace(PluginAuthAttemptRow attempt, Instant now) {
    OffsetDateTime timestamp = toOffsetDateTime(now);
    jdbc.sql(
            """
            insert into plugin_auth_attempt (
                owner_user_id, plugin_id, nonce_hash, config_version, region, expires_at,
                created_at, updated_at)
            values (:ownerUserId, :pluginId, :nonceHash, :configVersion, :region, :expiresAt,
                :createdAt, :updatedAt)
            on conflict (owner_user_id, plugin_id) do update
            set nonce_hash = excluded.nonce_hash, config_version = excluded.config_version,
                region = excluded.region, expires_at = excluded.expires_at,
                created_at = excluded.created_at, updated_at = excluded.updated_at
            """)
        .param("ownerUserId", attempt.ownerUserId())
        .param("pluginId", attempt.pluginId())
        .param("nonceHash", attempt.nonceHash())
        .param("configVersion", attempt.configVersion())
        .param("region", attempt.region())
        .param("expiresAt", toOffsetDateTime(attempt.expiresAt()))
        .param("createdAt", timestamp)
        .param("updatedAt", timestamp)
        .update();
  }

  /** 将命中的公开 nonce 摘要替换为只在服务内使用的认领摘要。 */
  public Optional<PluginAuthAttemptRow> claim(
      UUID ownerUserId,
      String pluginId,
      String nonceHash,
      String claimHash,
      long currentVersion,
      Instant now) {
    return jdbc.sql(
            """
            update plugin_auth_attempt set nonce_hash = :claimHash, updated_at = :now
            where owner_user_id = :ownerUserId and plugin_id = :pluginId
              and nonce_hash = :nonceHash and config_version = :configVersion
              and expires_at > :now
            returning *
            """)
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .param("nonceHash", nonceHash)
        .param("claimHash", claimHash)
        .param("configVersion", currentVersion)
        .param("now", toOffsetDateTime(now))
        .query(ROW_MAPPER)
        .optional();
  }

  /** 仅消费本次所有者、Plugin 与认领摘要匹配且仍未过期的行。 */
  public boolean consumeClaim(PluginAuthAttemptRow claim, Instant now) {
    return jdbc.sql(
                """
                delete from plugin_auth_attempt
                where owner_user_id = :ownerUserId and plugin_id = :pluginId
                  and nonce_hash = :claimHash and config_version = :configVersion
                  and expires_at > :now
                """)
            .param("ownerUserId", claim.ownerUserId())
            .param("pluginId", claim.pluginId())
            .param("claimHash", claim.nonceHash())
            .param("configVersion", claim.configVersion())
            .param("now", toOffsetDateTime(now))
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
