package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.dao.DataIntegrityViolationException;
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
import fun.fengwk.kkstudio.platform.persistence.PostgresqlIntegrityViolationClassifier;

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
          + "a.system_prompt,a.config,a.deleted_at,a.version,a.created_at,a.updated_at,"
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
            uuid(config, "environmentId"),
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
            PostgresJdbcTypes.toInstant(rs.getObject("deleted_at", OffsetDateTime.class)),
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

  public Agent getByName(UUID owner, String name) {
    return find(
        SELECT_COLUMNS
            + "where a.owner_user_id=:owner and a.deleted_at is null"
            + " and a.name_key=lower(btrim(normalize(:name, NFKC)))",
        owner,
        name);
  }

  public Agent getByNameForUpdate(UUID owner, String name) {
    return find(
        SELECT_COLUMNS
            + "where a.owner_user_id=:owner and a.deleted_at is null"
            + " and a.name_key=lower(btrim(normalize(:name, NFKC))) for update of a",
        owner,
        name);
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
    insertSubagents(agent, agent.subagentIds());
    return true;
  }

  boolean update(
      Agent agent,
      long expectedVersion,
      List<UUID> removedSubagentIds,
      List<UUID> addedSubagentIds) {
    int count =
        jdbcClient
            .sql(
                "update agent set"
                    + " name=:name,description=:description,driver=:driver,default_model_id=:modelId,system_prompt=:systemPrompt,config=cast(:config"
                    + " as jsonb),updated_at=greatest(updated_at,current_timestamp),version=version+1"
                    + " where owner_user_id=:owner and id=:id and version=:version and deleted_at"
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
                   (a.config->>'environmentId')::uuid as environment_id,
                   a.config->>'runtime' as runtime
            from unnest(:owners::uuid[], :ids::uuid[]) with ordinality as k(owner_id, id, ordinal)
            join agent a on a.owner_user_id = k.owner_id and a.id = k.id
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
    put(
        projected,
        "environmentId",
        agent.environmentId() == null ? null : agent.environmentId().toString());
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

  private static String encodeConfig(Agent agent) {
    ObjectNode config = MAPPER.createObjectNode();
    put(
        config,
        "environmentId",
        agent.environmentId() == null ? null : agent.environmentId().toString());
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

  private static UUID uuid(JsonNode config, String field) {
    String value = text(config, field);
    if (value == null) {
      return null;
    }
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException("stored agent " + field + " is invalid", error);
    }
  }

  private static void put(ObjectNode node, String field, String value) {
    if (value == null) {
      node.putNull(field);
    } else {
      node.put(field, value);
    }
  }
}
