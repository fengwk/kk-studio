package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Attempt writers hold the owner's plugin configuration lock. Expiry uses the database clock. */
@Repository
public class PluginAuthAttemptRepository {

  private static final RowMapper<PluginAuthAttemptRow> ROW_MAPPER =
      (rs, row) -> {
        String outcome = rs.getString("outcome");
        return new PluginAuthAttemptRow(
            rs.getObject("owner_user_id", UUID.class),
            rs.getString("plugin_id"),
            rs.getString("nonce_hash"),
            rs.getString("claim_hash"),
            rs.getLong("config_version"),
            rs.getString("region"),
            rs.getString("state_hash"),
            rs.getString("verifier"),
            outcome == null ? null : PluginAuthStatus.valueOf(outcome));
      };

  private static final String ACTIVE =
      """
      select a.* from plugin_auth_attempt a join plugin_configuration c
        on a.owner_user_id = c.owner_user_id and a.plugin_id = c.plugin_id
       and a.config_version = c.version
      join studio_user u on u.id = a.owner_user_id and u.disabled_at is null
      where a.plugin_id = :pluginId and a.expires_at > statement_timestamp()
      """;

  private final JdbcClient jdbc;

  public PluginAuthAttemptRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  public void replace(PluginAuthAttemptRow attempt, Duration ttl) {
    jdbc.sql(
            """
        insert into plugin_auth_attempt (
            owner_user_id, plugin_id, nonce_hash, config_version, region, state_hash, verifier,
            expires_at, created_at, updated_at)
        values (:ownerUserId, :pluginId, :nonceHash, :configVersion, :region, :stateHash, :verifier,
            statement_timestamp() + make_interval(secs => :ttlSeconds),
            statement_timestamp(), statement_timestamp())
        on conflict (owner_user_id, plugin_id) do update
        set nonce_hash = excluded.nonce_hash, claim_hash = null, outcome = null,
            config_version = excluded.config_version, region = excluded.region,
            state_hash = excluded.state_hash, verifier = excluded.verifier,
            expires_at = excluded.expires_at, created_at = excluded.created_at,
            updated_at = excluded.updated_at
        """)
        .param("ownerUserId", attempt.ownerUserId())
        .param("pluginId", attempt.pluginId())
        .param("nonceHash", attempt.nonceHash())
        .param("configVersion", attempt.configVersion())
        .param("region", attempt.region())
        .param("stateHash", attempt.stateHash())
        .param("verifier", attempt.verifier())
        .param("ttlSeconds", ttl.toMillis() / 1000.0)
        .update();
  }

  public Optional<PluginAuthAttemptRow> find(UUID owner, String plugin, String nonceHash) {
    return jdbc.sql(ACTIVE + " and a.owner_user_id = :owner and a.nonce_hash = :hash")
        .param("pluginId", plugin)
        .param("owner", owner)
        .param("hash", nonceHash)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<PluginAuthAttemptRow> findByState(String plugin, String stateHash) {
    return jdbc.sql(ACTIVE + " and a.state_hash = :hash")
        .param("pluginId", plugin)
        .param("hash", stateHash)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<PluginAuthAttemptRow> claim(PluginAuthAttemptRow attempt, String claimHash) {
    return jdbc.sql(
            """
        update plugin_auth_attempt set claim_hash = :claimHash, verifier = null, updated_at = statement_timestamp()
        where owner_user_id = :owner and plugin_id = :plugin and nonce_hash = :nonceHash
          and config_version = :version and claim_hash is null and outcome is null
          and expires_at > statement_timestamp()
          and exists (select 1 from studio_user u where u.id = :owner and u.disabled_at is null for share)
        returning *
        """)
        .param("owner", attempt.ownerUserId())
        .param("plugin", attempt.pluginId())
        .param("nonceHash", attempt.nonceHash())
        .param("version", attempt.configVersion())
        .param("claimHash", claimHash)
        .query(ROW_MAPPER)
        .optional();
  }

  public boolean finish(PluginAuthAttemptRow claim, PluginAuthStatus outcome, long version) {
    return jdbc.sql(
                """
        update plugin_auth_attempt set outcome = :outcome, config_version = :newVersion,
          claim_hash = null, verifier = null, updated_at = statement_timestamp()
        where owner_user_id = :owner and plugin_id = :plugin and nonce_hash = :nonceHash
          and config_version = :version and claim_hash = :claimHash and outcome is null
          and expires_at > statement_timestamp()
          and exists (select 1 from studio_user u where u.id = :owner and u.disabled_at is null for share)
        """)
            .param("owner", claim.ownerUserId())
            .param("plugin", claim.pluginId())
            .param("nonceHash", claim.nonceHash())
            .param("version", claim.configVersion())
            .param("claimHash", claim.claimHash())
            .param("outcome", outcome.name())
            .param("newVersion", version)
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
