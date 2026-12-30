package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes.toInstant;
import static fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes.toOffsetDateTime;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** {@code plugin_credential} 存取：每个所有者的每个已认证 Plugin 至多一行。 */
@Repository
public class PluginCredentialRepository {

  // 先锁定启用的所有者与匹配的凭据行；写回再按数据库当前时间检查租约，避免锁等待跨过截止时间。
  private static final String LOCK_REFRESH_LEASE =
      """
      with locked_lease as materialized (
          select refresh_lease_until from plugin_credential
          where owner_user_id = :ownerUserId and plugin_id = :pluginId
            and generation = :generation and refresh_lease_token = :leaseToken
            and version = :version
            and exists (
                select 1 from user_account u
                where u.id = :ownerUserId and u.disabled_at is null for share)
          for no key update
      )
      """;

  private static final RowMapper<PluginCredentialRow> ROW_MAPPER =
      (rs, row) ->
          new PluginCredentialRow(
              rs.getObject("owner_user_id", Long.class),
              rs.getObject("generation", UUID.class),
              rs.getString("plugin_id"),
              JsonValues.requireJsonObject(rs.getString("payload"), "payload"),
              PluginCredentialKind.valueOf(rs.getString("auth_kind")),
              rs.getString("region"),
              toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
              toInstant(rs.getObject("next_refresh_at", OffsetDateTime.class)),
              PluginCredentialStatus.valueOf(rs.getString("status")),
              toInstant(rs.getObject("last_refreshed_at", OffsetDateTime.class)),
              rs.getString("last_refresh_error"),
              rs.getObject("refresh_lease_token", UUID.class),
              toInstant(rs.getObject("refresh_lease_until", OffsetDateTime.class)),
              rs.getLong("version"));

  private final JdbcClient jdbc;

  public PluginCredentialRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  public Optional<PluginCredentialRow> find(Long ownerUserId, String pluginId) {
    return find(ownerUserId, pluginId, false);
  }

  /** 在已锁定配置行的事务中读取并锁定已有凭据，防止刷新并发更新。 */
  public Optional<PluginCredentialRow> lock(Long ownerUserId, String pluginId) {
    return find(ownerUserId, pluginId, true);
  }

  private Optional<PluginCredentialRow> find(Long ownerUserId, String pluginId, boolean lock) {
    return jdbc.sql(
            """
            select credential.* from plugin_credential credential
            join user_account u on u.id = credential.owner_user_id and u.disabled_at is null
            where credential.owner_user_id = :ownerUserId and credential.plugin_id = :pluginId
            """
                + (lock ? "for update of credential" : ""))
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .query(ROW_MAPPER)
        .optional();
  }

  /** 一条语句取得该所有者的配置和凭据，不能组合两个不同提交时刻的数据。 */
  public Optional<ConfiguredCredential> findConfigured(Long ownerUserId, String pluginId) {
    return jdbc.sql(
            """
            select credential.*, configuration.config, configuration.version as config_version
            from plugin_credential credential
            join user_account u on u.id = credential.owner_user_id and u.disabled_at is null
            join plugin_configuration configuration
              on configuration.owner_user_id = credential.owner_user_id
             and configuration.plugin_id = credential.plugin_id
            where credential.owner_user_id = :ownerUserId and credential.plugin_id = :pluginId
            """)
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .query(
            (rs, row) ->
                new ConfiguredCredential(
                    rs.getLong("config_version"),
                    JsonValues.requireJsonObject(rs.getString("config"), "config"),
                    ROW_MAPPER.mapRow(rs, row)))
        .optional();
  }

  public record ConfiguredCredential(
      long configVersion, String valuesJson, PluginCredentialRow credential) {}

  /** 写入一份新的已连接凭据：没有行时插入，有行时整体替换认证策略与载荷、重置代次并清空刷新租约。 */
  public void upsertConnected(
      Long ownerUserId,
      String pluginId,
      String payloadJson,
      PluginCredentialKind authKind,
      String region,
      Instant expiresAt,
      Instant nextRefreshAt) {
    jdbc.sql(
            """
            insert into plugin_credential (
                owner_user_id, plugin_id, payload, auth_kind, region, expires_at, next_refresh_at, status)
            values (:ownerUserId, :pluginId, cast(:payloadJson as json), :authKind, :region, :expiresAt, :nextRefreshAt, 'CONNECTED')
            on conflict (owner_user_id, plugin_id) do update
            set generation = gen_random_uuid(),
                payload = excluded.payload,
                auth_kind = excluded.auth_kind,
                region = excluded.region,
                expires_at = excluded.expires_at,
                next_refresh_at = excluded.next_refresh_at,
                status = 'CONNECTED',
                last_refreshed_at = null,
                last_refresh_error = null,
                refresh_lease_token = null,
                refresh_lease_until = null,
                version = plugin_credential.version + 1,
                updated_at = current_timestamp
            """)
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .param("payloadJson", payloadJson)
        .param("authKind", authKind.name())
        .param("region", region)
        .param("expiresAt", toOffsetDateTime(expiresAt))
        .param("nextRefreshAt", toOffsetDateTime(nextRefreshAt))
        .update();
  }

  public void delete(Long ownerUserId, String pluginId) {
    jdbc.sql(
            "delete from plugin_credential where owner_user_id = :ownerUserId and plugin_id = :pluginId")
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .update();
  }

  /** 调用期确定性拒绝：只作废同一所有者、同一代、同一版本的凭据。 */
  public boolean rejectUsed(
      Long ownerUserId, String pluginId, UUID generation, long version, String error) {
    return jdbc.sql(
                """
                update plugin_credential
                set status = 'REAUTH_REQUIRED', last_refresh_error = :error,
                    version = version + 1, updated_at = current_timestamp
                where owner_user_id = :ownerUserId and plugin_id = :pluginId
                  and generation = :generation and version = :version
                """)
            .param("error", error)
            .param("ownerUserId", ownerUserId)
            .param("pluginId", pluginId)
            .param("generation", generation)
            .param("version", version)
            .update()
        == 1;
  }

  /** 配置变化但凭据保留时切换其代际，使所有已发出的凭据句柄失效。若刷新租约仍在行上， 远端结果可能已发生，故将凭据标为结果未知而不允许立即重放。 */
  public void advanceGeneration(Long ownerUserId, String pluginId) {
    jdbc.sql(
            """
            update plugin_credential
            set generation = gen_random_uuid(), version = version + 1,
                status = case when refresh_lease_token is not null
                    then 'REFRESH_UNCERTAIN' else status end,
                last_refresh_error = case when refresh_lease_token is not null
                    then :uncertainError else last_refresh_error end,
                refresh_lease_token = null, refresh_lease_until = null,
                updated_at = current_timestamp
            where owner_user_id = :ownerUserId and plugin_id = :pluginId
            """)
        .param("uncertainError", PluginCredentialRow.GENERATION_ADVANCED_ERROR)
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .update();
  }

  /** 租约在数据库时钟下已过期而未终结的刷新结果未知：收敛为 {@code REFRESH_UNCERTAIN}。 */
  public int markExpiredLeasesUncertain(List<String> pluginIds, String error) {
    return jdbc.sql(
            """
            update plugin_credential credential
            set status = 'REFRESH_UNCERTAIN', last_refresh_error = :error,
                refresh_lease_token = null, refresh_lease_until = null,
                version = version + 1, updated_at = current_timestamp
            where credential.plugin_id in (:pluginIds)
              and exists (
                  select 1 from plugin_configuration configuration
                  where configuration.owner_user_id = credential.owner_user_id
                    and configuration.plugin_id = credential.plugin_id)
              and exists (
                  select 1 from user_account u
                  where u.id = credential.owner_user_id and u.disabled_at is null)
              and credential.auth_kind = 'INTERACTIVE'
              and credential.refresh_lease_token is not null
              and credential.refresh_lease_until <= statement_timestamp()
            """)
        .param("pluginIds", pluginIds)
        .param("error", error)
        .update();
  }

  /** 领取某个已安装 Plugin 的到期凭据并签发刷新租约；扫描跨所有者进行。已过期的非空租约必须 先收敛为结果未知，绝不直接抢占重放。 */
  public Optional<PluginCredentialRow> claimDue(
      List<String> pluginIds, Duration leaseDuration, UUID leaseToken) {
    return jdbc.sql(
            """
            with claimable as (
                select credential.owner_user_id, credential.plugin_id
                from plugin_credential credential
                join user_account u on u.id = credential.owner_user_id and u.disabled_at is null
                join plugin_configuration configuration
                  on configuration.owner_user_id = credential.owner_user_id
                 and configuration.plugin_id = credential.plugin_id
                where credential.plugin_id in (:pluginIds)
                  and credential.auth_kind = 'INTERACTIVE'
                  and credential.status in ('CONNECTED', 'REFRESH_FAILED')
                  and credential.next_refresh_at <= statement_timestamp()
                  and credential.refresh_lease_token is null
                order by credential.next_refresh_at, credential.plugin_id, credential.owner_user_id
                limit 1
                for update of credential skip locked
            )
            update plugin_credential credential
            set refresh_lease_token = :leaseToken,
                refresh_lease_until = date_trunc('milliseconds', statement_timestamp())
                    + :leaseMillis * interval '1 millisecond',
                version = credential.version + 1, updated_at = current_timestamp
            from claimable
            where credential.owner_user_id = claimable.owner_user_id
              and credential.plugin_id = claimable.plugin_id
            returning credential.*
            """)
        .param("pluginIds", pluginIds)
        .param("leaseMillis", leaseDuration.toMillis())
        .param("leaseToken", leaseToken)
        .query(ROW_MAPPER)
        .optional();
  }

  public boolean finalizeSuccess(
      PluginCredentialRow claimed,
      String payloadJson,
      String region,
      Instant expiresAt,
      Instant nextRefreshAt,
      Instant refreshedAt) {
    return jdbc.sql(
                LOCK_REFRESH_LEASE
                    + """
                    update plugin_credential
                    set payload = cast(:payloadJson as json), region = :region, expires_at = :expiresAt,
                        next_refresh_at = :nextRefreshAt, status = 'CONNECTED',
                        last_refreshed_at = :refreshedAt, last_refresh_error = null,
                        refresh_lease_token = null, refresh_lease_until = null,
                        version = version + 1, updated_at = current_timestamp
                    where owner_user_id = :ownerUserId and plugin_id = :pluginId
                      and auth_kind = 'INTERACTIVE' and region is not distinct from :region
                      and exists (select 1 from locked_lease where refresh_lease_until > clock_timestamp())
                    """)
            .param("payloadJson", payloadJson)
            .param("region", region)
            .param("expiresAt", toOffsetDateTime(expiresAt))
            .param("nextRefreshAt", toOffsetDateTime(nextRefreshAt))
            .param("refreshedAt", toOffsetDateTime(refreshedAt))
            .param("ownerUserId", claimed.ownerUserId())
            .param("pluginId", claimed.pluginId())
            .param("generation", claimed.generation())
            .param("leaseToken", claimed.refreshLeaseToken())
            .param("version", claimed.version())
            .update()
        == 1;
  }

  public boolean finalizeFailure(
      PluginCredentialRow claimed,
      PluginCredentialStatus status,
      Instant nextRefreshAt,
      String error) {
    return jdbc.sql(
                LOCK_REFRESH_LEASE
                    + """
                    update plugin_credential
                    set status = :status, next_refresh_at = :nextRefreshAt,
                        last_refresh_error = :error,
                        refresh_lease_token = null, refresh_lease_until = null,
                        version = version + 1, updated_at = current_timestamp
                    where owner_user_id = :ownerUserId and plugin_id = :pluginId
                      and exists (select 1 from locked_lease where refresh_lease_until > clock_timestamp())
                    """)
            .param("status", status.name())
            .param("nextRefreshAt", toOffsetDateTime(nextRefreshAt))
            .param("error", error)
            .param("ownerUserId", claimed.ownerUserId())
            .param("pluginId", claimed.pluginId())
            .param("generation", claimed.generation())
            .param("leaseToken", claimed.refreshLeaseToken())
            .param("version", claimed.version())
            .update()
        == 1;
  }

  /** 刷新器发出请求前确认所有者仍启用，且租约仍属于自己并未过期。 */
  public boolean ownsUnexpiredLease(PluginCredentialRow claimed) {
    return jdbc.sql(
                """
                select count(*) from plugin_credential
                where owner_user_id = :ownerUserId and plugin_id = :pluginId
                  and generation = :generation and refresh_lease_token = :leaseToken
                  and version = :version and refresh_lease_until > statement_timestamp()
                  and exists (
                      select 1 from user_account u
                      where u.id = :ownerUserId and u.disabled_at is null)
                """)
            .param("ownerUserId", claimed.ownerUserId())
            .param("pluginId", claimed.pluginId())
            .param("generation", claimed.generation())
            .param("leaseToken", claimed.refreshLeaseToken())
            .param("version", claimed.version())
            .query(Long.class)
            .single()
        == 1L;
  }

  /** 已启用所有者的已安装 Plugin 的最早下一次刷新时刻，用于调度下一次扫描。 */
  public Optional<Instant> earliestRefreshAt(List<String> pluginIds) {
    return jdbc
        .sql(
            """
            select min(credential.next_refresh_at) from plugin_credential credential
            join user_account u on u.id = credential.owner_user_id and u.disabled_at is null
            join plugin_configuration configuration
              on configuration.owner_user_id = credential.owner_user_id
             and configuration.plugin_id = credential.plugin_id
            where credential.plugin_id in (:pluginIds)
              and credential.auth_kind = 'INTERACTIVE'
              and credential.status in ('CONNECTED', 'REFRESH_FAILED')
              and (credential.refresh_lease_token is null
                   or credential.refresh_lease_until <= statement_timestamp())
            """)
        .param("pluginIds", pluginIds)
        .query((rs, row) -> toInstant(rs.getObject(1, OffsetDateTime.class)))
        .list()
        .stream()
        .filter(Objects::nonNull)
        .findFirst();
  }
}
