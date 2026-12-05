package fun.fengwk.kkstudio.platform.environment;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigCodec;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Environment persistence. Owner management writes hold the asset row's exclusive lock. */
@Repository
public class EnvironmentRepository {
  private static final String SELECT =
      """
      select id, owner_user_id, name, note, registration_token_hash,
             daemon_config::text as daemon_config_json, version, archived_at, created_at, updated_at
      from environment
      """;
  private static final RowMapper<Environment> ROW_MAPPER = EnvironmentRepository::mapRow;

  private final JdbcClient jdbc;
  private final EnvironmentChangeNotifier notifier;

  public EnvironmentRepository(JdbcClient jdbc, EnvironmentChangeNotifier notifier) {
    this.jdbc = jdbc;
    this.notifier = notifier;
  }

  public List<Environment> listNewestFirst(UUID owner) {
    return jdbc.sql(SELECT + "where owner_user_id = :owner order by updated_at desc, id")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list();
  }

  /** The configuration export contains no MCP credentials. */
  public List<Environment> listAll() {
    return jdbc.sql(SELECT + "where archived_at is null order by name, id")
        .query(
            (rs, rowNum) -> {
              Environment environment = mapRow(rs, rowNum);
              environment.setDaemonConfig(DaemonConfigCodec.redact(environment.getDaemonConfig()));
              return environment;
            })
        .list();
  }

  public Environment getById(UUID id) {
    return jdbc.sql(SELECT + "where id = :id")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  /** Legacy internal consumers cannot resolve ambiguous names. */
  public Environment getByName(String name) {
    List<Environment> matches =
        jdbc.sql(SELECT + "where name = :name and archived_at is null limit 2")
            .param("name", name)
            .query(ROW_MAPPER)
            .list();
    return matches.size() == 1 ? matches.getFirst() : null;
  }

  public Environment getByRegistrationTokenHash(String hash) {
    return jdbc.sql(
            SELECT
                + """
        where registration_token_hash = :hash and archived_at is null
          and exists (select 1 from studio_user u where u.id = owner_user_id and u.disabled_at is null)
        """)
        .param("hash", hash)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public Environment findOwned(UUID owner, UUID id, boolean lock) {
    return jdbc.sql(
            SELECT + "where owner_user_id = :owner and id = :id" + (lock ? " for update" : ""))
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
        insert into environment(id, owner_user_id, name, note, daemon_config, registration_token_hash)
        values (:id, :owner, :name, :note, cast(:config as jsonb), :hash)
        """)
                .param("id", environment.getId())
                .param("owner", environment.getOwnerUserId())
                .param("name", environment.getName())
                .param("note", environment.getNote())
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
        update environment set note = :note, daemon_config = cast(:config as jsonb),
          version = version + 1, updated_at = greatest(updated_at, current_timestamp)
        where id = :id and owner_user_id = :owner and archived_at is null and version = :version
        """)
                .param("id", environment.getId())
                .param("owner", environment.getOwnerUserId())
                .param("note", environment.getNote())
                .param("config", DaemonConfigCodec.write(environment.getDaemonConfig()))
                .param("version", expectedVersion)
                .update()
            == 1;
    if (updated) {
      notifier.environmentChanged(environment.getId());
    }
    return updated;
  }

  public boolean deleteById(UUID owner, UUID id, long expectedVersion) {
    EnvironmentChangeNotifier.requireTransaction();
    boolean deleted =
        jdbc.sql(
                    "delete from environment where id = :id and owner_user_id = :owner and version = :version")
                .param("id", id)
                .param("owner", owner)
                .param("version", expectedVersion)
                .update()
            == 1;
    if (deleted) {
      notifier.environmentChanged(id);
    }
    return deleted;
  }

  public void archive(UUID owner, UUID id) {
    EnvironmentChangeNotifier.requireTransaction();
    jdbc.sql(
            """
        update environment set archived_at = statement_timestamp(), registration_token_hash = null,
          bind_code_hash = null, bind_code_expires_at = null, version = version + 1,
          updated_at = greatest(updated_at, current_timestamp)
        where id = :id and owner_user_id = :owner and archived_at is null
        """)
        .param("id", id)
        .param("owner", owner)
        .update();
    jdbc.sql("delete from chat_space_environment where environment_id = :id")
        .param("id", id)
        .update();
    notifier.environmentArchived(id);
  }

  public Instant saveBindCode(UUID owner, UUID id, String codeHash) {
    EnvironmentChangeNotifier.requireTransaction();
    return jdbc.sql(
            """
        update environment set bind_code_hash = :hash,
          bind_code_expires_at = statement_timestamp() + interval '5 minutes'
        where id = :id and owner_user_id = :owner and archived_at is null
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
    // Wait for any reissue or archive before measuring expiry in the update statement.
    Environment environment = findOwned(owner.get(), id, true);
    if (environment == null || environment.getArchivedAt() != null) {
      return Optional.empty();
    }
    Optional<String> name =
        jdbc.sql(
                """
        update environment set bind_code_hash = null, bind_code_expires_at = null,
          registration_token_hash = :token, version = version + 1,
          updated_at = greatest(updated_at, current_timestamp)
        where id = :id and owner_user_id = :owner and archived_at is null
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

  public boolean hasActiveWork(UUID id) {
    return jdbc.sql(
            "select exists (select 1 from durable_work where required_environment_id = :id)")
        .param("id", id)
        .query(Boolean.class)
        .single();
  }

  private static Environment mapRow(ResultSet rs, int rowNum) throws SQLException {
    Environment environment = new Environment();
    environment.setId(rs.getObject("id", UUID.class));
    environment.setOwnerUserId(rs.getObject("owner_user_id", UUID.class));
    environment.setName(rs.getString("name"));
    environment.setNote(rs.getString("note"));
    environment.setRegistrationTokenHash(rs.getString("registration_token_hash"));
    environment.setDaemonConfig(DaemonConfigCodec.read(rs.getString("daemon_config_json")));
    environment.setVersion(rs.getLong("version"));
    environment.setArchivedAt(instant(rs, "archived_at"));
    environment.setCreatedAt(instant(rs, "created_at"));
    environment.setUpdatedAt(instant(rs, "updated_at"));
    return environment;
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
