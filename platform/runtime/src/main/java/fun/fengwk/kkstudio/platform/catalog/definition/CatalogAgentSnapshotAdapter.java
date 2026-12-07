package fun.fengwk.kkstudio.platform.catalog.definition;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.orchestration.AgentSnapshotResolver;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Adapts an already-authorized Catalog Agent snapshot to the Harness frozen identity port. */
@Component
public class CatalogAgentSnapshotAdapter implements AgentSnapshotResolver {
  private final AgentService agents;
  private final AgentRepository agentRepository;
  private final AgentAccessQuery access;
  private final JdbcClient jdbcClient;
  private final ObjectMapper objectMapper;

  public CatalogAgentSnapshotAdapter(
      AgentService agents,
      AgentRepository agentRepository,
      AgentAccessQuery access,
      JdbcClient jdbcClient,
      ObjectMapper objectMapper) {
    this.agents = Objects.requireNonNull(agents, "agents");
    this.agentRepository = Objects.requireNonNull(agentRepository, "agentRepository");
    this.access = Objects.requireNonNull(access, "access");
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
  }

  /**
   * Resolves the current owner and version after the caller has established use authorization and
   * locked all participating accounts. The explicit overload is preferred when those facts are
   * already available to the caller.
   */
  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public TurnIdentity.AgentSnapshot resolve(
      UUID agentId, @Nullable ExecutionSelection modelOverride) {
    var state = access.find(agentId).orElseThrow(() -> DomainException.notFound("agent"));
    Agent current = agentRepository.getById(state.ownerUserId(), agentId);
    if (current == null || current.archived()) {
      throw DomainException.notFound("agent");
    }
    return resolve(agentId, state.ownerUserId(), current.version(), modelOverride);
  }

  /** Resolves against owner and version facts obtained under the caller's authorization locks. */
  @Transactional(propagation = Propagation.MANDATORY)
  public TurnIdentity.AgentSnapshot resolve(
      UUID agentId,
      UUID expectedOwnerUserId,
      long expectedVersion,
      @Nullable ExecutionSelection modelOverride) {
    AgentSnapshot snapshot =
        agents.resolveSnapshot(agentId, expectedOwnerUserId, expectedVersion, modelOverride);
    return toTurnIdentity(snapshot);
  }

  /** Reads active owner-scoped Agent revision and driver without resolving default settings. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public AgentAccessQuery.OwnerRevisionDriver readOwnerRevisionDriver(UUID agentId, UUID ownerId) {
    return access
        .findOwnerRevisionDriver(ownerId, agentId)
        .orElseThrow(() -> DomainException.notFound("agent"));
  }

  /** Reads the default Agent snapshot without locking rows or performing external I/O. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public TurnIdentity.AgentSnapshot readDefault(UUID agentId, UUID authorizedOwnerId) {
    return toTurnIdentity(agents.resolveDefaultSnapshot(agentId, authorizedOwnerId));
  }

  private TurnIdentity.AgentSnapshot toTurnIdentity(AgentSnapshot snapshot) {
    Agent agent = snapshot.agent();
    ExecutionSelection effectiveSelection =
        snapshot.model() == null
            ? defaultSelection(agent)
            : BuiltinExecution.of(
                new ModelSelection(snapshot.model().name(), snapshot.effectiveVariant()));
    if (!agent.driver().equals(effectiveSelection.driver())) {
      throw DomainException.validation("agent", "execution selection does not match Agent driver");
    }
    BranchSettings settings = new BranchSettings(agent.name(), effectiveSelection);
    return new TurnIdentity.AgentSnapshot(
        agent.id(),
        snapshot.ownerUserId(),
        Long.toString(snapshot.version()),
        agent.driver(),
        settings,
        effectiveParameters(snapshot));
  }

  private ExecutionSelection defaultSelection(Agent agent) {
    if (agent.execution() != null) {
      return agent.execution();
    }
    if (!"local".equals(agent.driver())) {
      throw DomainException.validation("agent", "Agent has no executable default selection");
    }
    ObjectNode settings = objectMapper.createObjectNode();
    settings.put("runtime", agent.runtime());
    putNullable(settings, "model", agent.model());
    putNullable(settings, "effort", agent.effort());
    putNullable(settings, "nativeAgent", agent.nativeAgent());
    settings.set("launchArgs", objectMapper.valueToTree(agent.launchArgs()));
    try {
      return new ExecutionSelection("local", objectMapper.writeValueAsString(settings));
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode local Agent selection", error);
    }
  }

  private String effectiveParameters(AgentSnapshot snapshot) {
    Agent agent = snapshot.agent();
    ObjectNode root = objectMapper.createObjectNode();
    ObjectNode agentNode = root.putObject("agent");
    agentNode.put("id", agent.id().toString());
    agentNode.put("ownerId", snapshot.ownerUserId().toString());
    agentNode.put("name", agent.name());
    agentNode.put("description", agent.description());
    agentNode.put("driver", agent.driver());
    agentNode.put("version", snapshot.version());
    if (agent.systemPrompt() != null) {
      agentNode.put("systemPrompt", agent.systemPrompt());
    }
    if (agent.defaultModelId() != null) {
      agentNode.put("defaultModelId", agent.defaultModelId().toString());
    }
    if (agent.variant() != null) {
      agentNode.put("variant", agent.variant());
    }
    agentNode.set("tools", objectMapper.valueToTree(agent.tools()));
    agentNode.set("skills", objectMapper.valueToTree(agent.skills()));
    root.set("subagents", frozenSubagents(agent.ownerUserId(), agent.subagentIds()));
    if (agent.runtime() != null) {
      agentNode.put("runtime", agent.runtime());
    }
    putNullable(agentNode, "model", agent.model());
    putNullable(agentNode, "effort", agent.effort());
    putNullable(agentNode, "nativeAgent", agent.nativeAgent());
    agentNode.set("launchArgs", objectMapper.valueToTree(agent.launchArgs()));
    root.put("effectiveVariant", snapshot.effectiveVariant());
    if (snapshot.model() != null) {
      root.set("model", modelParameters(snapshot));
    }
    try {
      return objectMapper.writeValueAsString(root);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode frozen Agent parameters", error);
    }
  }

  private ArrayNode frozenSubagents(UUID ownerUserId, List<UUID> subagentIds) {
    ArrayNode subagents = objectMapper.createArrayNode();
    for (UUID subagentId : subagentIds) {
      Agent subagent = agentRepository.getById(ownerUserId, subagentId);
      if (subagent == null || subagent.archived()) {
        throw DomainException.validation("agent", "subagent reference is unavailable");
      }
      ObjectNode node = subagents.addObject();
      node.put("id", subagent.id().toString());
      node.put("name", subagent.name());
      node.put("description", subagent.description());
    }
    return subagents;
  }

  private ObjectNode modelParameters(AgentSnapshot snapshot) {
    Model model = snapshot.model();
    ObjectNode node = objectMapper.createObjectNode();
    node.put("id", model.id().toString());
    node.put("ownerId", model.ownerUserId().toString());
    node.put("name", model.name());
    node.put("kind", model.kind().name());
    node.put("version", model.version());
    if (model.providerId() != null) {
      node.put("providerId", model.providerId().toString());
      node.put("providerType", providerType(model.ownerUserId(), model.providerId()));
    }
    if (model.modelId() != null) {
      node.put("modelId", model.modelId());
    }
    if (model.configJson() != null) {
      try {
        node.set("config", objectMapper.readTree(model.configJson()));
      } catch (JacksonException error) {
        throw new IllegalStateException("stored Model configuration is invalid", error);
      }
    }
    node.put("effectiveVariant", snapshot.effectiveVariant());
    if (model.kind() == ModelKind.GROUP) {
      node.set("policy", objectMapper.readTree(model.groupConfigJson()));
      ArrayNode members = node.putArray("members");
      List<GroupMemberReference> references =
          groupMemberReferences(snapshot.ownerUserId(), model.id());
      for (GroupMemberReference member : references) {
        ObjectNode memberNode = members.addObject();
        memberNode.put("modelId", member.modelId().toString());
        memberNode.put("ownerId", snapshot.ownerUserId().toString());
        memberNode.put("name", member.modelName());
        memberNode.put("variant", member.variant());
        memberNode.put("providerId", member.providerId().toString());
        memberNode.put("providerType", member.providerType());
        memberNode.put("wireModelId", member.wireModelId());
        memberNode.set("config", objectMapper.readTree(member.config()));
      }
    }
    return node;
  }

  private List<GroupMemberReference> groupMemberReferences(UUID owner, UUID groupId) {
    return jdbcClient
        .sql(
            """
            select gm.member_model_id, m.name model_name, gm.variant, m.provider_id,
                p.provider_type, m.model_id wire_model_id, m.config
            from model_group_member gm
            join model m on m.owner_user_id=gm.owner_user_id and m.id=gm.member_model_id
            join provider p on p.owner_user_id=m.owner_user_id and p.id=m.provider_id
            where gm.owner_user_id=:owner and gm.group_model_id=:group order by gm.position
            """)
        .param("owner", owner)
        .param("group", groupId)
        .query(
            (rs, row) ->
                new GroupMemberReference(
                    rs.getObject("member_model_id", UUID.class),
                    rs.getString("model_name"),
                    rs.getString("variant"),
                    rs.getObject("provider_id", UUID.class),
                    rs.getString("provider_type"),
                    rs.getString("wire_model_id"),
                    rs.getString("config")))
        .list();
  }

  private static void putNullable(ObjectNode node, String key, String value) {
    if (value == null) {
      node.putNull(key);
    } else {
      node.put(key, value);
    }
  }

  private String providerType(UUID owner, UUID id) {
    return jdbcClient
        .sql("select provider_type from provider where owner_user_id=:owner and id=:id")
        .param("owner", owner)
        .param("id", id)
        .query(String.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("provider"));
  }

  private record GroupMemberReference(
      UUID modelId,
      String modelName,
      String variant,
      UUID providerId,
      String providerType,
      String wireModelId,
      String config) {}
}
