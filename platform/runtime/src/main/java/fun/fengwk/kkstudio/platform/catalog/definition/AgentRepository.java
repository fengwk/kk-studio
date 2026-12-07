package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Owner-scoped Agent persistence; product permissions are enforced by callers. */
@Repository
public class AgentRepository {
  private static final ObjectMapper MAPPER = HarnessJson.STRICT_DECIMAL;
  private static final String SELECT_COLUMNS =
      "select a.id,a.owner_user_id,a.name,a.description,a.driver,a.default_model_id,"
          + "a.system_prompt,a.config,a.archived_at,a.version,a.created_at,a.updated_at,"
          + "m.name as default_model_name from agent a left join model m "
          + "on m.owner_user_id=a.owner_user_id and m.id=a.default_model_id ";
  private static final RowMapper<Agent> ROW_MAPPER =
      (rs, row) -> {
        JsonNode config = MAPPER.readTree(rs.getString("config"));
        String driver = rs.getString("driver");
        String modelName = rs.getString("default_model_name");
        String variant = text(config, "variant");
        ExecutionSelection execution =
            "builtin".equals(driver) && modelName != null
                ? BuiltinExecution.of(new ModelSelection(modelName, variant))
                : null;
        return new Agent(
            rs.getObject("id", UUID.class),
            rs.getObject("owner_user_id", UUID.class),
            rs.getString("name"),
            rs.getString("description"),
            driver,
            rs.getObject("default_model_id", UUID.class),
            rs.getString("system_prompt"),
            variant,
            strings(config.path("tools")),
            strings(config.path("skills")),
            List.of(),
            List.of(),
            text(config, "runtime"),
            text(config, "model"),
            text(config, "effort"),
            text(config, "nativeAgent"),
            strings(config.path("launchArgs")),
            null,
            execution,
            PostgresJdbcTypes.toInstant(rs.getObject("archived_at", OffsetDateTime.class)),
            rs.getLong("version"),
            PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
            PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
      };

  private final JdbcClient jdbcClient;

  public AgentRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public List<Agent> listAll(UUID owner) {
    return jdbcClient
        .sql(SELECT_COLUMNS + "where a.owner_user_id=:owner order by a.name_key")
        .param("owner", owner)
        .query(ROW_MAPPER)
        .list()
        .stream()
        .map(this::withReferences)
        .toList();
  }

  public Agent getByName(UUID owner, String name) {
    return find(
        SELECT_COLUMNS
            + "where a.owner_user_id=:owner and a.name_key=lower(btrim(normalize(:name, NFKC)))",
        owner,
        name);
  }

  public Agent getByNameForUpdate(UUID owner, String name) {
    return find(
        SELECT_COLUMNS
            + "where a.owner_user_id=:owner and a.name_key=lower(btrim(normalize(:name, NFKC))) for"
            + " update of a",
        owner,
        name);
  }

  public Agent getById(UUID owner, UUID id) {
    return findById(owner, id, false);
  }

  public Agent getByIdForUpdate(UUID owner, UUID id) {
    return findById(owner, id, true);
  }

  public boolean create(Agent agent) {
    jdbcClient
        .sql(
            "insert into"
                + " agent(id,owner_user_id,name,description,driver,default_model_id,system_prompt,config)"
                + " values"
                + " (:id,:owner,:name,:description,:driver,:modelId,:systemPrompt,cast(:config as"
                + " jsonb))")
        .param("id", agent.id())
        .param("owner", agent.ownerUserId())
        .param("name", agent.name())
        .param("description", agent.description())
        .param("driver", agent.driver())
        .param("modelId", agent.defaultModelId())
        .param("systemPrompt", agent.systemPrompt())
        .param("config", encodeConfig(agent))
        .update();
    replaceSubagents(agent);
    return true;
  }

  public boolean update(Agent agent, long expectedVersion) {
    int count =
        jdbcClient
            .sql(
                "update agent set"
                    + " name=:name,description=:description,driver=:driver,default_model_id=:modelId,system_prompt=:systemPrompt,config=cast(:config"
                    + " as jsonb),updated_at=greatest(updated_at,current_timestamp),version=version+1"
                    + " where owner_user_id=:owner and id=:id and version=:version and archived_at"
                    + " is null")
            .param("name", agent.name())
            .param("description", agent.description())
            .param("driver", agent.driver())
            .param("modelId", agent.defaultModelId())
            .param("systemPrompt", agent.systemPrompt())
            .param("config", encodeConfig(agent))
            .param("owner", agent.ownerUserId())
            .param("id", agent.id())
            .param("version", expectedVersion)
            .update();
    if (count == 1) {
      replaceSubagents(agent);
    }
    return count == 1;
  }

  public boolean deleteById(UUID owner, UUID id, long expectedVersion) {
    return jdbcClient
            .sql("delete from agent where owner_user_id=:owner and id=:id and version=:version")
            .param("owner", owner)
            .param("id", id)
            .param("version", expectedVersion)
            .update()
        == 1;
  }

  public boolean archive(UUID owner, UUID id, long expectedVersion) {
    return jdbcClient
            .sql(
                "update agent set"
                    + " archived_at=current_timestamp,updated_at=greatest(updated_at,current_timestamp),version=version+1"
                    + " where owner_user_id=:owner and id=:id and archived_at is null and"
                    + " version=:version")
            .param("owner", owner)
            .param("id", id)
            .param("version", expectedVersion)
            .update()
        == 1;
  }

  public boolean restore(UUID owner, UUID id, long expectedVersion) {
    return jdbcClient
            .sql(
                "update agent set archived_at=null,updated_at=greatest(updated_at,current_timestamp),"
                    + "version=version+1 where owner_user_id=:owner and id=:id and archived_at is not null"
                    + " and version=:version")
            .param("owner", owner)
            .param("id", id)
            .param("version", expectedVersion)
            .update()
        == 1;
  }

  /** Lock owner-scoped Agent references in stable UUID order, then lock and validate the model. */
  public boolean lockReferences(UUID owner, UUID modelId, List<UUID> subagentIds) {
    return lockReferenceRows(owner, null, modelId, subagentIds, true, true);
  }

  public boolean lockMutationReferences(
      UUID owner, UUID agentId, UUID modelId, List<UUID> subagentIds) {
    return lockReferenceRows(owner, agentId, modelId, subagentIds, true, true);
  }

  /** Reuses the admission Agent share lock without upgrading it to a writer lock. */
  boolean shareSnapshotReferences(UUID owner, UUID agentId, UUID modelId, List<UUID> subagentIds) {
    return lockReferenceRows(owner, agentId, modelId, subagentIds, false, true);
  }

  /** Checks the same active snapshot references without taking row locks. */
  boolean activeSnapshotReferences(UUID owner, UUID agentId, UUID modelId, List<UUID> subagentIds) {
    return lockReferenceRows(owner, agentId, modelId, subagentIds, false, false);
  }

  private boolean lockReferenceRows(
      UUID owner,
      UUID targetId,
      UUID modelId,
      List<UUID> subagentIds,
      boolean mutation,
      boolean lockRows) {
    List<UUID> agentIds = new ArrayList<>(subagentIds);
    if (targetId != null) {
      agentIds.add(targetId);
    }
    agentIds = agentIds.stream().distinct().sorted().toList();
    // Snapshot callers already hold the root Agent share lock. Do not lock its subagents
    // after that boundary: a concurrent catalog writer can hold them in UUID order.
    List<UUID> lockIds = mutation ? agentIds : List.of(targetId);
    if (lockRows && !lockIds.isEmpty()) {
      jdbcClient
          .sql(
              "select id from agent where owner_user_id=:owner and id in (:ids) and archived_at is"
                  + " null order by id"
                  + (mutation ? " for update" : " for share"))
          .param("owner", owner)
          .param("ids", lockIds)
          .query(UUID.class)
          .list();
    }
    if (lockRows && modelId != null) {
      jdbcClient
          .sql(
              "select id from model where owner_user_id=:owner and id=:id"
                  + (mutation ? " for update" : " for share"))
          .param("owner", owner)
          .param("id", modelId)
          .query(UUID.class)
          .list();
    }
    long agentCount =
        agentIds.isEmpty()
            ? 0
            : jdbcClient
                .sql(
                    "select count(*) from agent where owner_user_id=:owner and id in (:ids) and"
                        + " archived_at is null")
                .param("owner", owner)
                .param("ids", agentIds)
                .query(Long.class)
                .single();
    boolean modelExists =
        modelId == null
            || jdbcClient
                .sql("select exists(select 1 from model where owner_user_id=:owner and id=:id)")
                .param("owner", owner)
                .param("id", modelId)
                .query(Boolean.class)
                .single();
    return agentCount == agentIds.size() && modelExists;
  }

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
            select a.id, a.name, a.description, a.driver, a.config->>'runtime' as runtime
            from unnest(:owners::uuid[], :ids::uuid[]) with ordinality as k(owner_id, id, ordinal)
            join agent a on a.owner_user_id = k.owner_id and a.id = k.id
            where a.archived_at is null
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
    List<String> names =
        jdbcClient
            .sql(
                "select s.name from agent_subagent r join agent s on"
                    + " s.owner_user_id=r.owner_user_id and s.id=r.subagent_id where"
                    + " r.owner_user_id=:owner and r.agent_id=:id order by s.name_key")
            .param("owner", agent.ownerUserId())
            .param("id", agent.id())
            .query(String.class)
            .list();
    ObjectNode projected = MAPPER.createObjectNode();
    projected.set("tools", MAPPER.valueToTree(agent.tools()));
    projected.set("skills", MAPPER.valueToTree(agent.skills()));
    ArrayNode subagents = projected.putArray("subagents");
    names.forEach(subagents::add);
    return agent.toBuilder()
        .subagentIds(ids)
        .subagentNames(names)
        .configJson(MAPPER.writeValueAsString(projected))
        .build();
  }

  private void replaceSubagents(Agent agent) {
    jdbcClient
        .sql("delete from agent_subagent where owner_user_id=:owner and agent_id=:id")
        .param("owner", agent.ownerUserId())
        .param("id", agent.id())
        .update();
    for (UUID subagent : agent.subagentIds()) {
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

  private Agent find(String sql, UUID owner, String name) {
    Agent agent =
        jdbcClient
            .sql(sql)
            .param("owner", owner)
            .param("name", name)
            .query(ROW_MAPPER)
            .optional()
            .orElse(null);
    return agent == null ? null : withReferences(agent);
  }

  private Agent findById(UUID owner, UUID id, boolean lock) {
    Agent agent =
        jdbcClient
            .sql(
                SELECT_COLUMNS
                    + "where a.owner_user_id=:owner and a.id=:id"
                    + (lock ? " for update of a" : ""))
            .param("owner", owner)
            .param("id", id)
            .query(ROW_MAPPER)
            .optional()
            .orElse(null);
    return agent == null ? null : withReferences(agent);
  }

  private static String encodeConfig(Agent agent) {
    ObjectNode config = MAPPER.createObjectNode();
    if (agent.variant() == null) {
      config.putNull("variant");
    } else {
      config.put("variant", agent.variant());
    }
    config.set("tools", MAPPER.valueToTree(agent.tools()));
    config.set("skills", MAPPER.valueToTree(agent.skills()));
    if ("local".equals(agent.driver())) {
      put(config, "runtime", agent.runtime());
      put(config, "model", agent.model());
      put(config, "effort", agent.effort());
      put(config, "nativeAgent", agent.nativeAgent());
      config.set("launchArgs", MAPPER.valueToTree(agent.launchArgs()));
    }
    return MAPPER.writeValueAsString(config);
  }

  private static List<String> strings(JsonNode node) {
    List<String> values = new ArrayList<>();
    if (node != null && node.isArray()) {
      node.forEach(value -> values.add(value.asText()));
    }
    return values;
  }

  private static String text(JsonNode config, String field) {
    JsonNode value = config.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static void put(ObjectNode node, String field, String value) {
    if (value == null) {
      node.putNull(field);
    } else {
      node.put(field, value);
    }
  }
}
