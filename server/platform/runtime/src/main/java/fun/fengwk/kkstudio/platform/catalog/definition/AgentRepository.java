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
import java.util.Set;
import java.util.UUID;

/** Owner-scoped Agent persistence; product permissions are enforced by callers. */
@Repository
public class AgentRepository {
  private static final String SELECT_COLUMNS =
      "select a.id,a.owner_user_id,a.name,a.description,a.driver,a.default_model_id,"
          + "a.system_prompt,a.environment_id,a.variant,a.tools,a.use_project_skills,"
          + "a.runtime,a.runtime_model,a.effort,a.native_agent,a.launch_args,"
          + "a.allow_delegation,a.deleted_at,a.version,a.created_at,a.updated_at from agent a ";
  private static final RowMapper<Agent> ROW_MAPPER =
      (rs, row) ->
          new Agent(
              rs.getObject("id", UUID.class),
              rs.getObject("owner_user_id", UUID.class),
              rs.getString("name"),
              rs.getString("description"),
              config(rs),
              List.of(),
              List.of(),
              rs.getBoolean("use_project_skills"),
              rs.getBoolean("allow_delegation"),
              List.of(),
              PostgresJdbcTypes.toInstant(rs.getObject("deleted_at", OffsetDateTime.class)),
              rs.getLong("version"),
              PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
              PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

  private final JdbcClient jdbcClient;

  public AgentRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public List<Agent> listAll(UUID owner) {
    return jdbcClient
        .sql(
            SELECT_COLUMNS
                + "where a.owner_user_id=:owner and a.deleted_at is null order by a.name_key")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list()
        .stream()
        .map(this::withReferences)
        .toList();
  }

  public Agent getByReference(UUID owner, AgentNameReference reference) {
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

  public Agent getById(UUID owner, UUID id) {
    return findById(owner, id, "");
  }

  public Agent getByIdForUpdate(UUID owner, UUID id) {
    return findById(owner, id, " for update of a");
  }

  Agent getByIdForShare(UUID owner, UUID id) {
    return findById(owner, id, " for share of a");
  }

  public boolean create(Agent agent) {
    bindConfig(
            jdbcClient
                .sql(
                    "insert into"
                        + " agent(id,owner_user_id,name,description,driver,default_model_id,system_prompt,"
                        + "environment_id,variant,tools,use_project_skills,allow_delegation,runtime,runtime_model,effort,"
                        + "native_agent,launch_args)"
                        + " values"
                        + " (:id,:owner,:name,:description,:driver,:modelId,:systemPrompt,:environmentId,"
                        + ":variant,:tools,:useProjectSkills,:allowDelegation,:runtime,:runtimeModel,:effort,:nativeAgent,"
                        + ":launchArgs)")
                .param("id", agent.id())
                .param("owner", agent.ownerUserId())
                .param("name", agent.name())
                .param("description", agent.description())
                .param("driver", agent.driver())
                .param("useProjectSkills", agent.useProjectSkills())
                .param("allowDelegation", agent.allowDelegation()),
            agent.config())
        .update();
    insertSubagents(agent, agent.subagentIds());
    insertSkills(agent);
    return true;
  }

  boolean update(
      Agent agent,
      long expectedVersion,
      List<UUID> removedSubagentIds,
      List<UUID> addedSubagentIds) {
    int count =
        bindConfig(
                jdbcClient
                    .sql(
                        "update agent set"
                            + " name=:name,description=:description,driver=:driver,default_model_id=:modelId,"
                            + "system_prompt=:systemPrompt,environment_id=:environmentId,variant=:variant,"
                            + "tools=:tools,use_project_skills=:useProjectSkills,allow_delegation=:allowDelegation,runtime=:runtime,"
                            + "runtime_model=:runtimeModel,effort=:effort,native_agent=:nativeAgent,"
                            + "launch_args=:launchArgs,updated_at=greatest(updated_at,current_timestamp),"
                            + "version=version+1"
                            + " where owner_user_id=:owner and id=:id and version=:version and deleted_at"
                            + " is null")
                    .param("name", agent.name())
                    .param("description", agent.description())
                    .param("driver", agent.driver())
                    .param("useProjectSkills", agent.useProjectSkills())
                    .param("allowDelegation", agent.allowDelegation())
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
      deleteSkills(agent.ownerUserId(), agent.id());
      insertSkills(agent);
    }
    return count == 1;
  }

  /**
   * Physically deletes an unreferenced Agent, or falls back via a PostgreSQL savepoint to
   * soft-deletion when historical schedules or sessions reference the row. Soft-deletion releases
   * outgoing subagent edges, skill selections, the default model reference, and the owner-scoped
   * active name index.
   */
  public boolean deleteOrSoftDelete(UUID owner, UUID id, long expectedVersion) {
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
      deleteSkills(owner, id);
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

  /** Lock owner-scoped Agent references in stable UUID order, then lock and validate the model. */
  public boolean lockReferences(UUID owner, UUID modelId, List<UUID> subagentIds) {
    return lockReferenceRows(owner, null, modelId, subagentIds);
  }

  public boolean lockMutationReferences(
      UUID owner, UUID agentId, UUID modelId, List<UUID> subagentIds) {
    return lockReferenceRows(owner, agentId, modelId, subagentIds);
  }

  private boolean lockReferenceRows(
      UUID owner, UUID targetId, UUID modelId, List<UUID> subagentIds) {
    List<UUID> agentIds = new ArrayList<>(subagentIds);
    if (targetId != null) {
      agentIds.add(targetId);
    }
    List<UUID> ids = agentIds.stream().distinct().toList();
    if (!ids.isEmpty()
        && jdbcClient
                .sql(
                    "select id from agent where owner_user_id=:owner and id in (:ids) and"
                        + " deleted_at is null order by id for update")
                .param("owner", owner)
                .param("ids", ids)
                .query(UUID.class)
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
            .query(UUID.class)
            .optional()
            .isPresent();
  }

  /**
   * Locks the selected skills in stable UUID order against deletion; callers lock Agent rows first.
   *
   * @return whether every skill exists and belongs to the owner
   */
  boolean lockSkills(UUID owner, List<UUID> skillIds) {
    return skillIds.isEmpty()
        || jdbcClient
                .sql(
                    "select id from skill where owner_user_id=:owner and id in (:ids)"
                        + " order by id for key share")
                .param("owner", owner)
                .param("ids", skillIds)
                .query(UUID.class)
                .list()
                .size()
            == skillIds.size();
  }

  /** Resolves exact skill names to IDs under the same ordered locks; absent names are omitted. */
  public Map<String, UUID> lockSkillsByName(UUID owner, Set<String> names) {
    Map<String, UUID> ids = new HashMap<>();
    if (!names.isEmpty()) {
      jdbcClient
          .sql(
              "select id,name from skill where owner_user_id=:owner and name in (:names)"
                  + " order by id for key share")
          .param("owner", owner)
          .param("names", names)
          .query(
              rs -> {
                ids.put(rs.getString("name"), rs.getObject("id", UUID.class));
              });
    }
    return ids;
  }

  /** Names of all skills in the owner's library. */
  public Set<String> skillNames(UUID owner) {
    return jdbcClient
        .sql("select name from skill where owner_user_id=:owner")
        .param("owner", owner)
        .query(String.class)
        .set();
  }

  boolean activeSubagents(UUID owner, List<UUID> ids) {
    return ids.isEmpty()
        || jdbcClient
                .sql(
                    "select count(*) from agent where owner_user_id=:owner and id in (:ids) and"
                        + " deleted_at is null")
                .param("owner", owner)
                .param("ids", ids)
                .query(Long.class)
                .single()
            == ids.size();
  }

  /** Locks the Agents that reference skills ahead of a skill-library removal, in UUID order. */
  public void lockSkillReferences(UUID owner, Collection<UUID> agentIds) {
    if (agentIds.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            "select id from agent where owner_user_id=:owner and id=any(:ids) order by id for update")
        .param("owner", owner)
        .param("ids", uuidArray(agentIds))
        .query(UUID.class)
        .list();
  }

  /** Active Agents referencing the given skills, ordered by name and id. */
  public List<SkillAgentReference> skillReferences(UUID owner, Collection<UUID> skillIds) {
    if (skillIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            select r.skill_id, a.id as agent_id, a.name as agent_name
            from agent_skill r
            join agent a on a.owner_user_id = r.owner_user_id and a.id = r.agent_id
            where r.owner_user_id = :owner and r.skill_id = any(:ids)
              and a.deleted_at is null
            order by a.name_key, a.id
            """)
        .param("owner", owner)
        .param("ids", uuidArray(skillIds))
        .query(SkillAgentReference.class)
        .list();
  }

  /** Removes skill selections from Agents and advances their versions. */
  public void removeSkillReferences(
      UUID owner, Collection<UUID> skillIds, Collection<UUID> agentIds) {
    jdbcClient
        .sql("delete from agent_skill where owner_user_id = :owner and skill_id = any(:ids)")
        .param("owner", owner)
        .param("ids", uuidArray(skillIds))
        .update();
    if (!agentIds.isEmpty()) {
      jdbcClient
          .sql(
              """
              update agent
              set version = version + 1, updated_at = greatest(updated_at, current_timestamp)
              where owner_user_id = :owner and id = any(:ids)
              """)
          .param("owner", owner)
          .param("ids", uuidArray(agentIds))
          .update();
    }
  }

  public record SkillAgentReference(UUID skillId, UUID agentId, String agentName) {}

  public boolean existsReferencingSubagent(UUID owner, UUID target) {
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
    UUID[] owners = keys.stream().map(AgentSharedProjection.Key::ownerId).toArray(UUID[]::new);
    UUID[] ids = keys.stream().map(AgentSharedProjection.Key::id).toArray(UUID[]::new);
    return jdbcClient
        .sql(
            """
            select k.owner_id, a.id, a.name, a.description, a.driver,
                   a.environment_id,
                   a.runtime, e.name as environment_name, null::boolean as environment_ready
            from unnest(:owners::uuid[], :ids::uuid[]) with ordinality as k(owner_id, id, ordinal)
            join agent a on a.owner_user_id = k.owner_id and a.id = k.id
            left join environment e on e.owner_user_id=a.owner_user_id and e.id=a.environment_id
            where a.deleted_at is null
            order by k.ordinal
            """)
        .param("owners", new SqlArrayValue("uuid", owners))
        .param("ids", new SqlArrayValue("uuid", ids))
        .query(AgentSharedProjection.class)
        .list();
  }

  private Agent withReferences(Agent agent) {
    List<UUID> ids =
        jdbcClient
            .sql(
                "select subagent_id from agent_subagent where owner_user_id=:owner and agent_id=:id"
                    + " order by subagent_id")
            .param("owner", agent.ownerUserId())
            .param("id", agent.id())
            .query(UUID.class)
            .list();
    List<UUID> skillIds = new ArrayList<>();
    List<String> skillNames = new ArrayList<>();
    jdbcClient
        .sql(
            "select s.id,s.name from agent_skill r join skill s on"
                + " s.owner_user_id=r.owner_user_id and s.id=r.skill_id where"
                + " r.owner_user_id=:owner and r.agent_id=:id order by r.position")
        .param("owner", agent.ownerUserId())
        .param("id", agent.id())
        .query(
            rs -> {
              skillIds.add(rs.getObject("id", UUID.class));
              skillNames.add(rs.getString("name"));
            });
    return agent.toBuilder().subagentIds(ids).skillIds(skillIds).skillNames(skillNames).build();
  }

  private void insertSubagents(Agent agent, List<UUID> subagentIds) {
    for (UUID subagent : subagentIds) {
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

  private void insertSkills(Agent agent) {
    if (agent.skillIds().isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            """
            insert into agent_skill(owner_user_id,agent_id,skill_id,position)
            select :owner, :agent, s.id, s.ordinal - 1
            from unnest(:ids::uuid[]) with ordinality as s(id, ordinal)
            """)
        .param("owner", agent.ownerUserId())
        .param("agent", agent.id())
        .param("ids", new SqlArrayValue("uuid", agent.skillIds().toArray()))
        .update();
  }

  private void deleteSkills(UUID owner, UUID agentId) {
    jdbcClient
        .sql("delete from agent_skill where owner_user_id=:owner and agent_id=:id")
        .param("owner", owner)
        .param("id", agentId)
        .update();
  }

  private Agent findById(UUID owner, UUID id, String lockClause) {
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
          rs.getObject("default_model_id", UUID.class),
          rs.getString("system_prompt"),
          rs.getString("variant"),
          strings(rs.getArray("tools")));
    }
    if ("local".equals(driver)) {
      return new AgentConfig.Local(
          rs.getObject("environment_id", UUID.class),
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

  private static SqlArrayValue uuidArray(Collection<UUID> ids) {
    return new SqlArrayValue("uuid", ids.toArray());
  }

  private static List<String> strings(Array array) throws SQLException {
    return Arrays.asList((String[]) array.getArray());
  }
}
