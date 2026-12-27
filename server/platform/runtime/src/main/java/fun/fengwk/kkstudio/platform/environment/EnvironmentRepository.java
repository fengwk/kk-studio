package fun.fengwk.kkstudio.platform.environment;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.persistence.PostgresqlIntegrityViolationClassifier;
import fun.fengwk.kkstudio.work.DurableWorkQueries;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Environment persistence. Owner management writes hold the asset row's exclusive lock. */
@Repository
public class EnvironmentRepository {
  private static final String SELECT =
      """
      select id, owner_user_id, name, description, relay_only, registration_token_hash,
             config::text as config_json, version, deleted_at, created_at, updated_at
      from environment
      """;
  private static final RowMapper<Environment> ROW_MAPPER = EnvironmentRepository::mapRow;

  private final JdbcClient jdbc;
  private final EnvironmentChangeNotifier notifier;
  private final DurableWorkQueries workQueries;

  public EnvironmentRepository(JdbcClient jdbc, EnvironmentChangeNotifier notifier) {
    this.jdbc = jdbc;
    this.notifier = notifier;
    this.workQueries = new DurableWorkQueries(jdbc);
  }

  public List<Environment> listNewestFirst(UUID owner) {
    return jdbc.sql(
            SELECT
                + "where owner_user_id = :owner and deleted_at is null order by updated_at desc, id")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list();
  }

  /** 配置同步同时读取软删除环境，仅用于识别仍绑定该环境的 Agent。 */
  public List<UUID> ownedActiveIds(Collection<UUID> owners) {
    if (owners.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            "select id from environment where owner_user_id in (:owners) and deleted_at is null")
        .param("owners", owners)
        .query(UUID.class)
        .list();
  }

  public List<Environment> listIncludingDeleted(UUID owner) {
    return jdbc.sql(SELECT + "where owner_user_id = :owner order by updated_at desc, id")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list();
  }

  public Environment getById(UUID id) {
    return jdbc.sql(SELECT + "where id = :id")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public Environment findOwned(UUID owner, UUID id, boolean lock) {
    return jdbc.sql(
            SELECT
                + "where owner_user_id = :owner and id = :id and deleted_at is null"
                + (lock ? " for update" : ""))
        .param("owner", owner)
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public boolean create(Environment environment) {
    EnvironmentChangeNotifier.requireTransaction();
    boolean created =
        jdbc.sql(
                    """
        insert into environment(id, owner_user_id, name, description, relay_only, config, registration_token_hash)
        values (:id, :owner, :name, :note, :relayOnly, cast(:config as jsonb), :hash)
        """)
                .param("id", environment.getId())
                .param("owner", environment.getOwnerUserId())
                .param("name", environment.getName())
                .param("note", environment.getNote())
                .param("relayOnly", environment.isRelayOnly())
                .param("config", DaemonConfigCodec.write(environment.getDaemonConfig()))
                .param("hash", environment.getRegistrationTokenHash())
                .update()
            == 1;
    if (created) {
      notifier.environmentChanged(environment.getId());
    }
    return created;
  }

  public boolean updateById(Environment environment, long expectedVersion) {
    EnvironmentChangeNotifier.requireTransaction();
    boolean updated =
        jdbc.sql(
                    """
        update environment set description = :note, relay_only = :relayOnly,
          config = cast(:config as jsonb),
          version = version + 1, updated_at = greatest(updated_at, current_timestamp)
        where id = :id and owner_user_id = :owner and deleted_at is null and version = :version
        """)
                .param("id", environment.getId())
                .param("owner", environment.getOwnerUserId())
                .param("note", environment.getNote())
                .param("relayOnly", environment.isRelayOnly())
                .param("config", DaemonConfigCodec.write(environment.getDaemonConfig()))
                .param("version", expectedVersion)
                .update()
            == 1;
    if (updated) {
      notifier.environmentChanged(environment.getId());
    }
    return updated;
  }

  /**
   * Physically deletes an unreferenced Environment, or falls back via a PostgreSQL savepoint to
   * soft-deletion when historical sessions, schedules, storage uploads, or durable work reference
   * the row. Soft-deletion clears credentials and releases the owner-scoped active name index.
   */
  public boolean deleteOrSoftDelete(UUID owner, UUID id, long expectedVersion) {
    EnvironmentChangeNotifier.requireTransaction();
    if (hasActiveWork(id)) {
      boolean removed = softDelete(owner, id, expectedVersion);
      if (removed) {
        notifier.environmentDeleted(id);
      }
      return removed;
    }
    jdbc.sql("savepoint env_physical_delete").update();
    boolean removed;
    try {
      removed =
          jdbc.sql(
                      "delete from environment where id = :id and owner_user_id = :owner and deleted_at is null and version = :version")
                  .param("id", id)
                  .param("owner", owner)
                  .param("version", expectedVersion)
                  .update()
              == 1;
      jdbc.sql("release savepoint env_physical_delete").update();
    } catch (DataIntegrityViolationException error) {
      if (!PostgresqlIntegrityViolationClassifier.isForeignKeyViolation(error)) {
        throw error;
      }
      jdbc.sql("rollback to savepoint env_physical_delete").update();
      jdbc.sql("release savepoint env_physical_delete").update();
      removed = softDelete(owner, id, expectedVersion);
    }
    if (removed) {
      notifier.environmentDeleted(id);
    }
    return removed;
  }

  private boolean softDelete(UUID owner, UUID id, long expectedVersion) {
    return jdbc.sql(
                """
                  update environment
                  set deleted_at = statement_timestamp(),
                      registration_token_hash = null,
                      bind_code_hash = null,
                      bind_code_expires_at = null,
                      version = version + 1,
                      updated_at = greatest(updated_at, current_timestamp)
                  where id = :id and owner_user_id = :owner and deleted_at is null and version = :version
                  """)
            .param("id", id)
            .param("owner", owner)
            .param("version", expectedVersion)
            .update()
        == 1;
  }

  public Instant saveBindCode(UUID owner, UUID id, String codeHash) {
    EnvironmentChangeNotifier.requireTransaction();
    return jdbc.sql(
            """
        update environment set updated_at = current_timestamp, bind_code_hash = :hash,
          bind_code_expires_at = statement_timestamp() + interval '30 minutes'
        where id = :id and owner_user_id = :owner and deleted_at is null
        returning bind_code_expires_at
        """)
        .param("id", id)
        .param("owner", owner)
        .param("hash", codeHash)
        .query((rs, rowNum) -> instant(rs, "bind_code_expires_at"))
        .single();
  }

  /** Lock the enabled owner before writing the asset, serializing with account disable. */
  public Optional<String> redeemBindCode(UUID id, String codeHash, String tokenHash) {
    EnvironmentChangeNotifier.requireTransaction();
    Optional<UUID> owner =
        jdbc.sql(
                """
        select u.id from studio_user u join environment e on e.owner_user_id = u.id
        where e.id = :id and u.disabled_at is null for share of u
        """)
            .param("id", id)
            .query(UUID.class)
            .optional();
    if (owner.isEmpty()) {
      return Optional.empty();
    }
    // Wait for any reissue or delete before measuring expiry in the update statement.
    Environment environment = findOwned(owner.get(), id, true);
    if (environment == null || environment.getDeletedAt() != null) {
      return Optional.empty();
    }
    Optional<String> name =
        jdbc.sql(
                """
        update environment set bind_code_hash = null, bind_code_expires_at = null,
          registration_token_hash = :token, version = version + 1,
          updated_at = greatest(updated_at, current_timestamp)
        where id = :id and owner_user_id = :owner and deleted_at is null
          and bind_code_hash = :code and bind_code_expires_at > statement_timestamp()
        returning name
        """)
            .param("id", id)
            .param("owner", owner.get())
            .param("code", codeHash)
            .param("token", tokenHash)
            .query(String.class)
            .optional();
    name.ifPresent(ignored -> notifier.environmentChanged(id));
    return name;
  }

  /** 环境策略判断：本环境 ID 作为路由键是否仍被任一 Work 引用。 */
  public boolean hasActiveWork(UUID id) {
    return workQueries.existsByRouteKey(id);
  }

  private static Environment mapRow(ResultSet rs, int rowNum) throws SQLException {
    Environment environment = new Environment();
    environment.setId(rs.getObject("id", UUID.class));
    environment.setOwnerUserId(rs.getObject("owner_user_id", UUID.class));
    environment.setName(rs.getString("name"));
    environment.setNote(rs.getString("description"));
    environment.setRelayOnly(rs.getBoolean("relay_only"));
    environment.setRegistrationTokenHash(rs.getString("registration_token_hash"));
    environment.setDaemonConfig(DaemonConfigCodec.read(rs.getString("config_json")));
    environment.setVersion(rs.getLong("version"));
    environment.setDeletedAt(instant(rs, "deleted_at"));
    environment.setCreatedAt(instant(rs, "created_at"));
    environment.setUpdatedAt(instant(rs, "updated_at"));
    return environment;
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
