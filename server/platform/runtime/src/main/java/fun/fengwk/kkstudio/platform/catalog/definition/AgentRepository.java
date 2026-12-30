package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;
import fun.fengwk.kkstudio.platform.persistence.PostgresqlIntegrityViolationClassifier;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Owner-scoped Agent persistence; product permissions are enforced by callers. */
@Repository
public class AgentRepository {
  private static final String SELECT_COLUMNS =
      "select a.id,a.owner_user_id,a.name,a.description,a.driver,a.default_model_id,"
          + "a.system_prompt,a.environment_id,a.variant,a.tools,"
          + "a.runtime,a.runtime_model,a.effort,a.native_agent,a.launch_args,"
          + "a.cli_permissions,a.deleted_at,a.version,a.created_at,a.updated_at from agent a ";
  private static final RowMapper<Agent> ROW_MAPPER =
      (rs, row) ->
          new Agent(
              rs.getObject("id", Long.class),
              rs.getObject("owner_user_id", Long.class),
              rs.getString("name"),
              rs.getString("description"),
              config(rs),
              strings(rs.getArray("cli_permissions")),
              List.of(),
              PostgresJdbcTypes.toInstant(rs.getObject("deleted_at", OffsetDateTime.class)),
              rs.getLong("version"),
              PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
              PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

  private final JdbcClient jdbcClient;

  public AgentRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public List<Agent> listAll(Long owner) {
    List<Agent> agents =
        jdbcClient
            .sql(
                SELECT_COLUMNS
                    + "where a.owner_user_id=:owner and a.deleted_at is null order by a.name_key")
            .param("owner", owner)
            .query(ROW_MAPPER)
            .list();
    return withReferences(owner, agents);
  }

  public Agent getByReference(Long owner, AgentNameReference reference) {
    String sql =
        SELECT_COLUMNS
            + "left join environment e on e.owner_user_id=a.owner_user_id and e.id=a.environment_id "
            + "where a.owner_user_id=:owner and a.deleted_at is null "
            + "and a.name_key=lower(btrim(normalize(:name, NFKC))) "
            + (reference.environment() == null
                ? "and a.environment_id is null"
                : "and e.deleted_at is null and e.name_key=lower(btrim(normalize(:environment, NFKC)))");
    var query = jdbcClient.sql(sql).param("owner", owner).param("name", reference.name());
    if (reference.environment() != null) {
      query = query.param("environment", reference.environment());
    }
    return query.query(ROW_MAPPER).optional().map(this::withReferences).orElse(null);
  }

  public Agent getById(Long owner, Long id) {
    return findById(owner, id, "");
  }

  public Agent getByIdForUpdate(Long owner, Long id) {
    return findById(owner, id, " for update of a");
  }

  Agent getByIdForShare(Long owner, Long id) {
    return findById(owner, id, " for share of a");
  }

  public boolean create(Agent agent) {
    bindConfig(
            jdbcClient
                .sql(
                    "insert into"
                        + " agent(id,owner_user_id,name,description,driver,default_model_id,system_prompt,"
                        + "environment_id,variant,tools,cli_permissions,runtime,runtime_model,effort,"
                        + "native_agent,launch_args)"
                        + " values"
                        + " (:id,:owner,:name,:description,:driver,:modelId,:systemPrompt,:environmentId,"
                        + ":variant,:tools,:cliPermissions,:runtime,:runtimeModel,:effort,:nativeAgent,"
                        + ":launchArgs)")
                .param("id", agent.id())
                .param("owner", agent.ownerUserId())
                .param("name", agent.name())
                .param("description", agent.description())
                .param("driver", agent.driver())
                .param("cliPermissions", textArray(agent.cliPermissions())),
            agent.config())
        .update();
    insertSubagents(agent, agent.subagentIds());
    return true;
  }

  boolean update(
      Agent agent,
      long expectedVersion,
      List<Long> removedSubagentIds,
      List<Long> addedSubagentIds) {
    int count =
        bindConfig(
                jdbcClient
                    .sql(
                        "update agent set"
                            + " name=:name,description=:description,driver=:driver,default_model_id=:modelId,"
                            + "system_prompt=:systemPrompt,environment_id=:environmentId,variant=:variant,"
                            + "tools=:tools,cli_permissions=:cliPermissions,runtime=:runtime,"
                            + "runtime_model=:runtimeModel,effort=:effort,native_agent=:nativeAgent,"
                            + "launch_args=:launchArgs,updated_at=greatest(updated_at,current_timestamp),"
                            + "version=version+1"
                            + " where owner_user_id=:owner and id=:id and version=:version and deleted_at"
                            + " is null")
                    .param("name", agent.name())
                    .param("description", agent.description())
                    .param("driver", agent.driver())
                    .param("cliPermissions", textArray(agent.cliPermissions()))
                    .param("owner", agent.ownerUserId())
                    .param("id", agent.id())
                    .param("version", expectedVersion),
                agent.config())
            .update();
    if (count == 1) {
      if (!removedSubagentIds.isEmpty()) {
        jdbcClient
            .sql(
                "delete from agent_subagent where owner_user_id=:owner and agent_id=:id"
                    + " and subagent_id in (:removed)")
            .param("owner", agent.ownerUserId())
            .param("id", agent.id())
            .param("removed", removedSubagentIds)
            .update();
      }
      insertSubagents(agent, addedSubagentIds);
    }
    return count == 1;
  }

  /**
   * Physically deletes an unreferenced Agent, or falls back via a PostgreSQL savepoint to
   * soft-deletion when historical schedules or sessions reference the row. Soft-deletion releases
   * outgoing subagent edges, the default model reference, and the owner-scoped active name index.
   */
  public boolean deleteOrSoftDelete(Long owner, Long id, long expectedVersion) {
    jdbcClient.sql("savepoint agent_physical_delete").update();
    try {
      boolean deleted =
          jdbcClient
                  .sql(
                      "delete from agent where owner_user_id=:owner and id=:id"
                          + " and deleted_at is null and version=:version")
                  .param("owner", owner)
                  .param("id", id)
                  .param("version", expectedVersion)
                  .update()
              == 1;
      jdbcClient.sql("release savepoint agent_physical_delete").update();
      return deleted;
    } catch (DataIntegrityViolationException error) {
      if (!PostgresqlIntegrityViolationClassifier.isForeignKeyViolation(error)) {
        throw error;
      }
      jdbcClient.sql("rollback to savepoint agent_physical_delete").update();
      jdbcClient.sql("release savepoint agent_physical_delete").update();
      jdbcClient
          .sql("delete from agent_subagent where owner_user_id=:owner and agent_id=:id")
          .param("owner", owner)
          .param("id", id)
          .update();
      return jdbcClient
              .sql(
                  "update agent set deleted_at=statement_timestamp(),default_model_id=null,"
                      + "updated_at=greatest(updated_at,current_timestamp),version=version+1"
                      + " where owner_user_id=:owner and id=:id and deleted_at is null"
                      + " and version=:version")
              .param("owner", owner)
              .param("id", id)
              .param("version", expectedVersion)
              .update()
          == 1;
    }
  }

  /** Lock owner-scoped Agent references in stable Long order, then lock and validate the model. */
  public boolean lockReferences(Long owner, Long modelId, List<Long> subagentIds) {
    return lockReferenceRows(owner, null, modelId, subagentIds);
  }

  public boolean lockMutationReferences(
      Long owner, Long agentId, Long modelId, List<Long> subagentIds) {
    return lockReferenceRows(owner, agentId, modelId, subagentIds);
  }

  private boolean lockReferenceRows(
      Long owner, Long targetId, Long modelId, List<Long> subagentIds) {
    List<Long> agentIds = new ArrayList<>(subagentIds);
    if (targetId != null) {
      agentIds.add(targetId);
    }
    List<Long> ids = agentIds.stream().distinct().toList();
    if (!ids.isEmpty()
        && jdbcClient
                .sql(
                    "select id from agent where owner_user_id=:owner and id in (:ids) and"
                        + " deleted_at is null order by id for update")
                .param("owner", owner)
                .param("ids", ids)
                .query(Long.class)
                .list()
                .size()
            != ids.size()) {
      return false;
    }
    return modelId == null
        || jdbcClient
            .sql("select id from model where owner_user_id=:owner and id=:id for update")
            .param("owner", owner)
            .param("id", modelId)
            .query(Long.class)
            .optional()
            .isPresent();
  }

  Map<Long, AgentRuntime.SubagentRuntime> findActiveSubagents(Long owner, List<Long> ids) {
    return jdbcClient
        .sql(
            "select id,name,description,environment_id from agent"
                + " where owner_user_id=:owner and id=any(:ids) and deleted_at is null")
        .param("owner", owner)
        .param("ids", idArray(ids))
        .query(
            (rs, row) ->
                new AgentRuntime.SubagentRuntime(
                    rs.getObject("id", Long.class),
                    rs.getString("name"),
                    rs.getString("description"),
                    rs.getObject("environment_id", Long.class)))
        .list()
        .stream()
        .collect(Collectors.toMap(AgentRuntime.SubagentRuntime::id, Function.identity()));
  }

  public boolean existsReferencingSubagent(Long owner, Long target) {
    return jdbcClient
        .sql(
            "select exists(select 1 from agent_subagent where owner_user_id=:owner and"
                + " subagent_id=:id)")
        .param("owner", owner)
        .param("id", target)
        .query(Boolean.class)
        .single();
  }

  public List<AgentSharedProjection> sharedProjections(List<AgentSharedProjection.Key> keys) {
    if (keys.isEmpty()) {
      return List.of();
    }
    Long[] owners = keys.stream().map(AgentSharedProjection.Key::ownerId).toArray(Long[]::new);
    Long[] ids = keys.stream().map(AgentSharedProjection.Key::id).toArray(Long[]::new);
    return jdbcClient
        .sql(
            """
            select k.owner_id, a.id, a.name, a.description, a.driver,
                   a.environment_id,
                   a.runtime, e.name as environment_name, null::boolean as environment_ready
            from unnest(:owners::bigint[], :ids::bigint[]) with ordinality as k(owner_id, id, ordinal)
            join agent a on a.owner_user_id = k.owner_id and a.id = k.id
            left join environment e on e.owner_user_id=a.owner_user_id and e.id=a.environment_id
            where a.deleted_at is null
            order by k.ordinal
            """)
        .param("owners", new SqlArrayValue("bigint", owners))
        .param("ids", new SqlArrayValue("bigint", ids))
        .query(AgentSharedProjection.class)
        .list();
  }

  private Agent withReferences(Agent agent) {
    return withReferences(agent.ownerUserId(), List.of(agent)).getFirst();
  }

  private List<Agent> withReferences(Long owner, List<Agent> agents) {
    if (agents.isEmpty()) {
      return List.of();
    }
    Map<Long, List<Long>> refs = new HashMap<>();
    for (Agent agent : agents) {
      refs.put(agent.id(), new ArrayList<>());
    }
    jdbcClient
        .sql(
            "select agent_id, subagent_id from agent_subagent where owner_user_id=:owner and agent_id=any(:ids) order by agent_id, subagent_id")
        .param("owner", owner)
        .param("ids", idArray(refs.keySet()))
        .query(
            rs -> {
              refs.get(rs.getLong("agent_id")).add(rs.getLong("subagent_id"));
            });
    return agents.stream()
        .map(
            agent -> {
              var ref = refs.get(agent.id());
              return agent.toBuilder().subagentIds(ref).build();
            })
        .toList();
  }

  private void insertSubagents(Agent agent, List<Long> subagentIds) {
    for (Long subagent : subagentIds) {
      jdbcClient
          .sql(
              "insert into agent_subagent(owner_user_id,agent_id,subagent_id) values"
                  + " (:owner,:agent,:subagent)")
          .param("owner", agent.ownerUserId())
          .param("agent", agent.id())
          .param("subagent", subagent)
          .update();
    }
  }

  private Agent findById(Long owner, Long id, String lockClause) {
    Agent agent =
        jdbcClient
            .sql(SELECT_COLUMNS + "where a.owner_user_id=:owner and a.id=:id" + lockClause)
            .param("owner", owner)
            .param("id", id)
            .query(ROW_MAPPER)
            .optional()
            .orElse(null);
    return agent == null ? null : withReferences(agent);
  }

  private static AgentConfig config(ResultSet rs) throws SQLException {
    String driver = rs.getString("driver");
    if ("builtin".equals(driver)) {
      return new AgentConfig.Builtin(
          rs.getObject("default_model_id", Long.class),
          rs.getString("system_prompt"),
          rs.getString("variant"),
          strings(rs.getArray("tools")));
    }
    if ("local".equals(driver)) {
      return new AgentConfig.Local(
          rs.getObject("environment_id", Long.class),
          rs.getString("runtime"),
          rs.getString("runtime_model"),
          rs.getString("effort"),
          rs.getString("native_agent"),
          strings(rs.getArray("launch_args")));
    }
    throw new IllegalStateException("unsupported Agent driver: " + driver);
  }

  private static JdbcClient.StatementSpec bindConfig(
      JdbcClient.StatementSpec statement, AgentConfig config) {
    if (config instanceof AgentConfig.Builtin builtin) {
      return statement
          .param("modelId", builtin.defaultModelId())
          .param("systemPrompt", builtin.systemPrompt())
          .param("environmentId", (Object) null)
          .param("variant", builtin.variant())
          .param("tools", textArray(builtin.tools()))
          .param("runtime", (Object) null)
          .param("runtimeModel", (Object) null)
          .param("effort", (Object) null)
          .param("nativeAgent", (Object) null)
          .param("launchArgs", textArray(List.of()));
    }
    if (config instanceof AgentConfig.Local local) {
      return statement
          .param("modelId", (Object) null)
          .param("systemPrompt", (Object) null)
          .param("environmentId", local.environmentId())
          .param("variant", (Object) null)
          .param("tools", textArray(List.of()))
          .param("runtime", local.runtime())
          .param("runtimeModel", local.model())
          .param("effort", local.effort())
          .param("nativeAgent", local.nativeAgent())
          .param("launchArgs", textArray(local.launchArgs()));
    }
    throw new IllegalArgumentException("unsupported Agent config");
  }

  private static SqlArrayValue textArray(Collection<String> values) {
    return new SqlArrayValue("text", values.toArray(String[]::new));
  }

  private static SqlArrayValue idArray(Collection<Long> ids) {
    return new SqlArrayValue("bigint", ids.toArray());
  }

  private static List<String> strings(Array array) throws SQLException {
    return Arrays.asList((String[]) array.getArray());
  }
}
