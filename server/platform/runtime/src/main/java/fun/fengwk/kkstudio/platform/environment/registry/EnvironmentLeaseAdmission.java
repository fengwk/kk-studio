package fun.fengwk.kkstudio.platform.environment.registry;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.RegistrationTokens;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventLevel;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventType;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 握手准入的路由租约抢占：短事务先锁归属账号，再锁 Environment 行，再用单条 PostgreSQL upsert 校验 archive、注册
 * token、路由代次与租约有效期；成功时同时更新实例身份、公钥、路由代次与 CONNECTING 事件。
 *
 * <p>只有真实 upsert 成功（Acquired）才在提交前发布 {@code environment_changed}；认证拒绝、过期快照与活跃租约抢占失败都不写行，保持静默。行锁顺序与
 * {@link EnvironmentRegistry} 的围栏写一致：先锁 {@code environment} 卡片行，再写 {@code environment_connection}。
 */
final class EnvironmentLeaseAdmission {

  private static final String TRY_ACQUIRE_SQL =
      """
      with locked_env as materialized (
          select id, deleted_at is null as active,
                 coalesce(registration_token_hash = :tokenHash, false) as token_valid
          from environment
          where id = :environmentId
            and owner_user_id = :ownerId
          for update
      ),
      current_route as materialized (
          select route_generation
          from environment_connection
          where environment_id = (select id from locked_env)
      ),
      route_match as materialized (
          select
              (cast(:expectedGeneration as uuid) is null and not exists (select 1 from current_route))
              or exists (
                  select 1 from current_route
                  where route_generation = cast(:expectedGeneration as uuid)
              ) as matches
      ),
      tried_upsert as (
          insert into environment_connection (
              environment_id, cluster_node_id, lease_token, daemon_instance_id,
              route_generation, daemon_public_key, status, ready_metadata,
              enabled_capabilities, capability_configuration_problems, recent_events, last_seen_at,
              lease_until, owner_authorization_epoch
          )
          select
              id, :ownerNodeId, :leaseToken, :daemonInstanceId,
              :routeGeneration, :daemonPublicKey, 'CONNECTING', null, null, '[]'::jsonb,
              jsonb_build_array(cast(:connectingEvent as jsonb)), clock_timestamp(),
              clock_timestamp() + (:leaseMillis * interval '1 millisecond'), :ownerEpoch
          from locked_env
          where active = true and token_valid = true and :ownerEnabled = true
            and (select matches from route_match)
          on conflict (environment_id) do update
          set updated_at = current_timestamp, cluster_node_id = excluded.cluster_node_id,
              lease_token = excluded.lease_token,
              daemon_instance_id = excluded.daemon_instance_id,
              route_generation = excluded.route_generation,
              daemon_public_key = excluded.daemon_public_key,
              status = 'CONNECTING',
              enabled_capabilities = null,
              capability_configuration_problems = '[]'::jsonb,
              recent_events = case
                  when jsonb_array_length(environment_connection.recent_events) >= :maxRecentEvents
                      then (environment_connection.recent_events - 0) || excluded.recent_events
                      else environment_connection.recent_events || excluded.recent_events
                  end,
              last_seen_at = clock_timestamp(),
              lease_until = clock_timestamp() + (:leaseMillis * interval '1 millisecond'),
              owner_authorization_epoch = excluded.owner_authorization_epoch
          where environment_connection.route_generation = cast(:expectedGeneration as uuid)
            and (environment_connection.lease_until <= clock_timestamp()
                 or environment_connection.owner_authorization_epoch <> excluded.owner_authorization_epoch)
          returning environment_connection.lease_token, environment_connection.route_generation
      )
      select lease_token, route_generation, 'ACQUIRED' as result_type
      from tried_upsert
      union all
      select null::uuid, null::uuid,
             case
                when not exists (select 1 from locked_env) then 'NOT_FOUND'
                when not (select active from locked_env) then 'DELETED'
                when not (select token_valid from locked_env) then 'INVALID_TOKEN'
                when :ownerEnabled = false then 'OWNER_DISABLED'
                when not (select matches from route_match) then 'STALE_GENERATION'
                else 'ACTIVE_ROUTE'
             end as result_type
      from (select 1) as dummy
      where not exists (select 1 from tried_upsert)
      """;

  private final JdbcClient jdbcClient;
  private final UUID ownerNodeId;
  private final Clock clock;
  private final TransactionTemplate transactionTemplate;
  private final EnvironmentChangeNotifier notifier;
  private final StudioUserLock users;
  private final EnvironmentStateCodec stateCodec = new EnvironmentStateCodec();

  EnvironmentLeaseAdmission(
      JdbcClient jdbcClient,
      UUID ownerNodeId,
      Clock clock,
      TransactionTemplate transactionTemplate,
      EnvironmentChangeNotifier notifier,
      StudioUserLock users) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    this.ownerNodeId = Objects.requireNonNull(ownerNodeId, "ownerNodeId");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
    this.notifier = Objects.requireNonNull(notifier, "notifier");
    this.users = Objects.requireNonNull(users, "users");
  }

  /** Atomically validates the registration and route snapshot before replacing an expired route. */
  LeaseBindResult tryAcquire(
      EnvironmentId environmentId,
      String registrationToken,
      UUID daemonInstanceId,
      byte[] daemonPublicKey,
      UUID expectedGeneration,
      Duration leaseDuration) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(registrationToken, "registrationToken");
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(daemonPublicKey, "daemonPublicKey");
    Objects.requireNonNull(leaseDuration, "leaseDuration");
    if (daemonPublicKey.length != 32) {
      throw new IllegalArgumentException("daemonPublicKey must contain 32 bytes");
    }
    UUID newLeaseToken = UUID.randomUUID();
    UUID newRouteGeneration = UUID.randomUUID();
    String connectingEvent = connectingEvent();
    Optional<AcquireRow> acquired =
        acquire(
            environmentId,
            registrationToken,
            daemonInstanceId,
            daemonPublicKey,
            expectedGeneration,
            leaseDuration,
            newLeaseToken,
            newRouteGeneration,
            connectingEvent);
    if (acquired.isEmpty()) {
      return new LeaseBindResult.RetryLater("route acquisition returned no row: " + environmentId);
    }
    return toBindResult(environmentId, acquired.get());
  }

  /** 构造随租约一起写入的事件；{@code message} 是固定事实，绝不承载 Daemon 输入。 */
  private String connectingEvent() {
    return stateCodec.encodeEvent(
        new EnvironmentEvent(
            clock.instant(),
            EnvironmentEventLevel.INFO,
            EnvironmentEventType.CONNECTING,
            "daemon connection accepted"));
  }

  private Optional<AcquireRow> acquire(
      EnvironmentId environmentId,
      String registrationToken,
      UUID daemonInstanceId,
      byte[] daemonPublicKey,
      UUID expectedGeneration,
      Duration leaseDuration,
      UUID newLeaseToken,
      UUID newRouteGeneration,
      String connectingEvent) {
    return transactionTemplate.execute(
        status -> {
          UUID ownerId =
              jdbcClient
                  .sql("select owner_user_id from environment where id = :environmentId")
                  .param("environmentId", environmentId.value())
                  .query(UUID.class)
                  .optional()
                  .orElse(null);
          if (ownerId == null) {
            return Optional.of(new AcquireRow(null, null, "NOT_FOUND"));
          }
          var owner = users.shareAccess(ownerId);
          if (owner == null) {
            return Optional.of(new AcquireRow(null, null, "NOT_FOUND"));
          }
          List<AcquireRow> rows =
              jdbcClient
                  .sql(TRY_ACQUIRE_SQL)
                  .param("tokenHash", RegistrationTokens.hash(registrationToken))
                  .param("environmentId", environmentId.value())
                  .param("ownerId", ownerId)
                  .param("ownerEnabled", owner.enabled())
                  .param("ownerEpoch", owner.authorizationEpoch())
                  .param("ownerNodeId", ownerNodeId)
                  .param("leaseToken", newLeaseToken)
                  .param("daemonInstanceId", daemonInstanceId)
                  .param("routeGeneration", newRouteGeneration)
                  .param("daemonPublicKey", daemonPublicKey)
                  .param("expectedGeneration", expectedGeneration)
                  .param("connectingEvent", connectingEvent)
                  .param("leaseMillis", leaseDuration.toMillis())
                  .param("maxRecentEvents", EnvironmentConnection.MAX_RECENT_EVENTS)
                  .query(
                      (rs, rowNum) ->
                          new AcquireRow(
                              (UUID) rs.getObject("lease_token"),
                              (UUID) rs.getObject("route_generation"),
                              rs.getString("result_type")))
                  .list();
          if (rows.isEmpty()) {
            return Optional.<AcquireRow>empty();
          }
          AcquireRow candidate = rows.get(0);
          if (candidate.leaseToken() != null && candidate.routeGeneration() != null) {
            notifier.environmentChanged(environmentId.value());
          }
          return Optional.of(candidate);
        });
  }

  private static LeaseBindResult toBindResult(EnvironmentId environmentId, AcquireRow row) {
    if (row.leaseToken() != null && row.routeGeneration() != null) {
      return new LeaseBindResult.Acquired(row.leaseToken(), row.routeGeneration());
    }
    return switch (row.resultType()) {
      case "NOT_FOUND" -> new LeaseBindResult.Rejected("environment not found: " + environmentId);
      case "DELETED" -> new LeaseBindResult.Rejected("environment is deleted: " + environmentId);
      case "INVALID_TOKEN" -> new LeaseBindResult.Rejected(
          "invalid registration token for environment: " + environmentId);
      case "STALE_GENERATION" -> new LeaseBindResult.Rejected(
          "environment route generation is stale: " + environmentId);
      case "ACTIVE_ROUTE" -> new LeaseBindResult.RetryLater(
          "environment " + environmentId + " is actively held by another connection");
      case "OWNER_DISABLED" -> new LeaseBindResult.RetryLater(
          "environment owner is temporarily disabled: " + environmentId);
      default -> new LeaseBindResult.RetryLater(
          "route acquisition failed for environment: " + environmentId);
    };
  }

  private record AcquireRow(UUID leaseToken, UUID routeGeneration, String resultType) {}
}
