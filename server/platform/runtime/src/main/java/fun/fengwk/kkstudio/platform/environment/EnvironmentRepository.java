package fun.fengwk.kkstudio.platform.environment;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.persistence.PostgresqlIntegrityViolationClassifier;
import fun.fengwk.kkstudio.work.DurableWorkQueries;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

  public List<Environment> listNewestFirst(Long owner) {
    return jdbc.sql(
            SELECT
                + "where owner_user_id = :owner and deleted_at is null order by updated_at desc, id")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list();
  }

  public record SelectedPackage(Long id, String name, Long blobId) {}

  public List<SelectedPackage> selectedPackages(Long environment, Long owner) {
    return jdbc.sql(
            """
        select p.id,p.name,p.blob_id from environment_skill_package r
        join skill_package p on p.id=r.skill_package_id
        where r.environment_id=? and p.owner_user_id=? order by r.position
        """)
        .params(environment, owner)
        .query(SelectedPackage.class)
        .list();
  }

  /** 配置同步同时读取软删除环境，仅用于识别仍绑定该环境的 Agent。 */
  public List<Environment> listIncludingDeleted(Long owner) {
    return jdbc.sql(SELECT + "where owner_user_id = :owner order by updated_at desc, id")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list();
  }

  public Environment getById(Long id) {
    return jdbc.sql(SELECT + "where id = :id")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public Environment findOwned(Long owner, Long id, boolean lock) {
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

  enum Asset {
    MCP("mcp_server"),
    SKILL("skill_package");
    final String table;

    Asset(String table) {
      this.table = table;
    }
  }

  // Acquire catalog rows in ID order before locking an existing environment.
  List<Long> lockSelection(Long owner, Asset asset, List<String> ids) {
    if (ids == null) {
      throw DomainException.validation(asset.table, "Selection must be a list");
    }
    var selected = new LinkedHashSet<Long>();
    for (String id : ids) {
      try {
        if (id == null || !selected.add(DecimalLongs.parsePositive(id, asset.table))) {
          throw new IllegalArgumentException();
        }
      } catch (IllegalArgumentException invalid) {
        throw DomainException.validation(asset.table, "Expected distinct positive decimal IDs");
      }
    }
    if (!selected.isEmpty()) {
      var locked =
          jdbc.sql(
                  "select id from "
                      + asset.table
                      + " where owner_user_id=:owner and id in (:ids) order by id for share")
              .param("owner", owner)
              .param("ids", selected)
              .query(Long.class)
              .list();
      if (locked.size() != selected.size()) {
        throw DomainException.notFound(asset.table);
      }
    }
    return List.copyOf(selected);
  }

  public record Selection(List<String> mcpServerNames, List<String> skillPackageNames) {}

  public Map<Long, Selection> selectedNames(Long owner) {
    return jdbc.sql(
            """
            select e.id,
                   array(select a.name from environment_mcp_server s
                         join mcp_server a on a.id=s.mcp_server_id and a.owner_user_id=e.owner_user_id
                         where s.environment_id=e.id order by s.position),
                   array(select a.name from environment_skill_package s
                         join skill_package a on a.id=s.skill_package_id and a.owner_user_id=e.owner_user_id
                         where s.environment_id=e.id order by s.position)
            from environment e where e.owner_user_id=? and e.deleted_at is null
            """)
        .param(owner)
        .query(
            rs -> {
              Map<Long, Selection> result = new LinkedHashMap<>();
              while (rs.next()) {
                result.put(
                    rs.getLong(1),
                    new Selection(
                        List.of((String[]) rs.getArray(2).getArray()),
                        List.of((String[]) rs.getArray(3).getArray())));
              }
              return result;
            });
  }

  public List<String> lockServerIds(Long owner, List<String> names) {
    return lockNamed(owner, names, Asset.MCP);
  }

  public List<String> lockPackageIds(Long owner, List<String> names) {
    return lockNamed(owner, names, Asset.SKILL);
  }

  private List<String> lockNamed(Long owner, List<String> names, Asset asset) {
    if (names.isEmpty()) {
      return List.of();
    }
    var ids = new LinkedHashMap<String, String>();
    jdbc.sql(
            "select name,id from "
                + asset.table
                + " where owner_user_id=:owner and name in (:names) order by id for share")
        .param("owner", owner)
        .param("names", names)
        .query(
            rs -> {
              while (rs.next()) {
                ids.put(rs.getString(1), rs.getString(2));
              }
              return ids;
            });
    if (ids.size() != names.size()) {
      throw DomainException.notFound(asset.table);
    }
    return names.stream().map(ids::get).toList();
  }

  List<String> selectedIds(Long environment, Asset asset) {
    return jdbc
        .sql(
            "select "
                + asset.table
                + "_id from environment_"
                + asset.table
                + " where environment_id=? order by position")
        .param(environment)
        .query(Long.class)
        .list()
        .stream()
        .map(Object::toString)
        .toList();
  }

  void replaceSelection(Long environment, Asset asset, List<Long> ids) {
    jdbc.sql("delete from environment_" + asset.table + " where environment_id=?")
        .param(environment)
        .update();
    for (int i = 0; i < ids.size(); i++) {
      jdbc.sql(
              "insert into environment_"
                  + asset.table
                  + "(environment_id,"
                  + asset.table
                  + "_id,position) values (?,?,?)")
          .params(environment, ids.get(i), i)
          .update();
    }
  }

  public Map<String, DaemonMcpServerConfiguration> selectedMcpServers(Environment environment) {
    var servers = new LinkedHashMap<String, DaemonMcpServerConfiguration>();
    jdbc.sql(
            """
       select s.name,s.config::text from environment_mcp_server r
       join mcp_server s on s.id=r.mcp_server_id
       where r.environment_id=? and s.owner_user_id=? order by r.position
       """)
        .params(environment.getId(), environment.getOwnerUserId())
        .query(
            rs -> {
              String name = rs.getString(1);
              servers.put(name, DaemonConfigCodec.readServer(name, rs.getString(2)));
            });
    return servers;
  }

  public DaemonConfigDTO runtimeConfig(Environment environment) {
    var config = DaemonConfigCodec.read(environment.getConfigJson());
    config.setMcpServers(selectedMcpServers(environment));
    var variables = new LinkedHashMap<String, String>();
    jdbc.sql(
            """
        select v.key,v.value from environment_skill_package r
        join skill_package p on p.id=r.skill_package_id
        cross join lateral jsonb_each_text(p.env) v
        where r.environment_id=? and p.owner_user_id=? order by r.position,v.key
        """)
        .params(environment.getId(), environment.getOwnerUserId())
        .query(
            rs -> {
              variables.put(rs.getString(1), rs.getString(2));
            });
    config.setSkillVariables(variables);
    return EnvironmentService.validateDaemonConfig(config);
  }

  void refreshMcp(Long owner, long server) {
    refreshSelected(owner, Asset.MCP, server);
  }

  List<Long> refreshSelected(Long owner, Asset asset, long assetId) {
    EnvironmentChangeNotifier.requireTransaction();
    var selected =
        jdbc.sql(
                """
        select e.id from environment e join environment_%1$s r on e.id=r.environment_id
        where e.owner_user_id=? and e.deleted_at is null and r.%1$s_id=? order by e.id for update of e
        """
                    .formatted(asset.table))
            .params(owner, assetId)
            .query(Long.class)
            .list();
    var refreshed = new ArrayList<Long>();
    for (Long id : selected) {
      // A concurrent deselection may have committed while we waited for the Environment lock.
      if (selectedIds(id, asset).contains(Long.toString(assetId))) {
        var env = findOwned(owner, id, false);
        runtimeConfig(env);
        if (!updateById(env, env.getVersion())) {
          throw new IllegalStateException("Locked environment could not be updated");
        }
        refreshed.add(id);
      }
    }
    return refreshed;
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
                .param("config", environment.getConfigJson())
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
                .param("config", environment.getConfigJson())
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
  public boolean deleteOrSoftDelete(Long owner, Long id, long expectedVersion) {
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

  private boolean softDelete(Long owner, Long id, long expectedVersion) {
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

  public Instant saveBindCode(Long owner, Long id, String codeHash) {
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
  public Optional<String> redeemBindCode(Long id, String codeHash, String tokenHash) {
    EnvironmentChangeNotifier.requireTransaction();
    Optional<Long> owner =
        jdbc.sql(
                """
        select u.id from user_account u join environment e on e.owner_user_id = u.id
        where e.id = :id and u.disabled_at is null for share of u
        """)
            .param("id", id)
            .query(Long.class)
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
  public boolean hasActiveWork(Long id) {
    return workQueries.existsByRouteKey(id);
  }

  private static Environment mapRow(ResultSet rs, int rowNum) throws SQLException {
    Environment environment = new Environment();
    environment.setId(rs.getObject("id", Long.class));
    environment.setOwnerUserId(rs.getObject("owner_user_id", Long.class));
    environment.setName(rs.getString("name"));
    environment.setNote(rs.getString("description"));
    environment.setRelayOnly(rs.getBoolean("relay_only"));
    environment.setRegistrationTokenHash(rs.getString("registration_token_hash"));
    environment.setConfigJson(rs.getString("config_json"));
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
