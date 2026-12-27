package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Reads Agent ownership and current availability for platform authorization. */
@Component
public class AgentAccessQuery {

  public record SelectedSkill(UUID id, String name, UUID blobId) {}

  /** Skills of enabled owners with at least one active reference. */
  public List<SelectedSkill> selectedSkills(Collection<UUID> owners) {
    return jdbcClient
        .sql(
            """
        select s.id,s.name,s.blob_id from skill s
        join studio_user u on u.id=s.owner_user_id and u.disabled_at is null
        where s.owner_user_id in (:owners) and exists (
          select 1 from agent_skill r join agent a on a.id=r.agent_id
          where r.skill_id=s.id and a.deleted_at is null)
        order by s.id
        """)
        .param("owners", owners)
        .query(SelectedSkill.class)
        .list();
  }

  /** Skills selected by the given Agents and their delegatable subagents, for enabled owners. */
  public List<SelectedSkill> sharedAgentSkills(Collection<UUID> agentIds) {
    if (agentIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
        with recursive reachable(id) as (
          select a.id from agent a where a.id in (:agents) and a.deleted_at is null
          union
          select sub.subagent_id from reachable parent
          join agent_subagent sub on sub.agent_id = parent.id
          join agent child on child.id = sub.subagent_id and child.deleted_at is null
        )
        select distinct s.id, s.name, s.blob_id
        from reachable r
        join agent_skill rk on rk.agent_id = r.id
        join skill s on s.id = rk.skill_id
        join studio_user u on u.id = s.owner_user_id and u.disabled_at is null
        order by s.id
        """)
        .param("agents", agentIds)
        .query(SelectedSkill.class)
        .list();
  }

  /** The Agent and every same-owner Agent that can reach it through delegation edges. */
  public List<UUID> delegationAncestors(UUID owner, UUID agentId) {
    return jdbcClient
        .sql(
            """
        with recursive ancestors(id) as (
          select a.id from agent a
          where a.owner_user_id=:owner and a.id=:agent and a.deleted_at is null
          union
          select sub.agent_id from ancestors child
          join agent_subagent sub on sub.owner_user_id=:owner and sub.subagent_id = child.id
          join agent parent on parent.owner_user_id=:owner and parent.id = sub.agent_id
            and parent.deleted_at is null
        )
        select id from ancestors order by id
        """)
        .param("owner", owner)
        .param("agent", agentId)
        .query(UUID.class)
        .list();
  }

  public record GroupMemberReference(
      UUID modelId,
      String modelName,
      String variant,
      UUID providerId,
      String providerType,
      String wireModelId,
      String config) {}

  /** Batched response-only Agent facts. */
  public record DisplayRow(
      UUID id,
      UUID ownerUserId,
      String name,
      String driver,
      UUID defaultModelId,
      String variant,
      String model,
      String effort,
      boolean deleted) {}

  private final JdbcClient jdbcClient;

  public AgentAccessQuery(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  /** Only nondeleted Agents can authorize execution; their owners are checked as a batch. */
  public Map<UUID, UUID> activeOwners(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    return jdbcClient
        .sql("select id, owner_user_id from agent where id in (:ids) and deleted_at is null")
        .param("ids", ids)
        .query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
        .list()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /**
   * Cross-session delegation switch for an enabled owner acting as themselves; never an internal
   * subagent edge.
   */
  public boolean allowsDelegation(UUID actorId, UUID agentId) {
    return jdbcClient
        .sql(
            """
            select exists (
              select 1 from agent a
              join studio_user u on u.id = a.owner_user_id
              where a.id = :agentId and a.owner_user_id = :actorId
                and u.disabled_at is null and a.deleted_at is null and a.allow_delegation
            )
            """)
        .param("agentId", Objects.requireNonNull(agentId, "agentId"))
        .param("actorId", Objects.requireNonNull(actorId, "actorId"))
        .query(Boolean.class)
        .single();
  }

  public record Edge(UUID parent, UUID child) {}

  public Map<Edge, Long> delegationEpochs(Set<Edge> edges) {
    if (edges.isEmpty()) {
      return Map.of();
    }
    var requested = List.copyOf(edges);
    return jdbcClient
        .sql(
            """
            select agent_id, subagent_id, authorization_epoch
            from unnest(:parents, :children) as requested(agent_id, subagent_id)
            join agent_subagent using (agent_id, subagent_id)
            """)
        .param("parents", new SqlArrayValue("uuid", requested.stream().map(Edge::parent).toArray()))
        .param("children", new SqlArrayValue("uuid", requested.stream().map(Edge::child).toArray()))
        .query(
            (rs, row) ->
                Map.entry(
                    new Edge(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                    rs.getLong(3)))
        .list()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /** Check the exact owner-scoped edge; locking callers already hold both Agent rows. */
  public boolean lockDelegation(UUID owner, UUID parent, UUID child) {
    return jdbcClient
        .sql(
            "select 1 from agent_subagent where owner_user_id=:owner and agent_id=:parent"
                + " and subagent_id=:child for share")
        .param("owner", owner)
        .param("parent", parent)
        .param("child", child)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  /** Reads display facts for the requested Agent identities within one read transaction. */
  public List<DisplayRow> findDisplayRows(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            select a.id, a.owner_user_id, a.name, a.driver, a.default_model_id,
                   a.variant,
                   a.runtime_model as model,
                   a.effort,
                   a.deleted_at is not null as deleted
            from agent a
            where a.id in (:ids)
            """)
        .param("ids", ids)
        .query(
            (rs, rowNum) ->
                new DisplayRow(
                    rs.getObject("id", UUID.class),
                    rs.getObject("owner_user_id", UUID.class),
                    rs.getString("name"),
                    rs.getString("driver"),
                    rs.getObject("default_model_id", UUID.class),
                    rs.getString("variant"),
                    rs.getString("model"),
                    rs.getString("effort"),
                    rs.getBoolean("deleted")))
        .list();
  }

  /** Reads the current Agent owner, deletion state, and owner account state. */
  public Optional<AssetAccessState> find(UUID id) {
    return jdbcClient
        .sql(
            """
            select a.owner_user_id,
                   a.deleted_at is not null as deleted,
                   u.disabled_at is null as owner_enabled
            from agent a
            join studio_user u on u.id = a.owner_user_id
            where a.id = :id
            """)
        .param("id", id)
        .query(
            (rs, rowNum) ->
                new AssetAccessState(
                    rs.getObject("owner_user_id", UUID.class),
                    rs.getBoolean("deleted"),
                    rs.getBoolean("owner_enabled")))
        .optional();
  }

  /**
   * Holds a shared lock on the Agent row and then reads its current authorization state in a
   * separate statement. The caller must already hold the Actor and discovered owner account locks
   * in stable order, and compare the returned owner with the discovered owner.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<AssetAccessState> lock(UUID id) {
    boolean exists =
        jdbcClient
            .sql("select id from agent where id = :id for share")
            .param("id", id)
            .query(UUID.class)
            .optional()
            .isPresent();
    if (!exists) {
      return Optional.empty();
    }
    return find(id);
  }

  /** Reads ordered model-group member facts for freezing a snapshot within the owner scope. */
  public List<GroupMemberReference> groupMemberReferences(UUID owner, UUID groupId) {
    return jdbcClient
        .sql(
            """
            select gm.member_model_id, m.name model_name, gm.variant, m.provider_id,
                p.kind, m.upstream_model_id wire_model_id, m.config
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
                    rs.getString("kind"),
                    rs.getString("wire_model_id"),
                    rs.getString("config")))
        .list();
  }

  /** Reads the provider type for a single owner-scoped Provider. */
  public String providerType(UUID owner, UUID id) {
    return jdbcClient
        .sql("select kind from provider where owner_user_id=:owner and id=:id")
        .param("owner", owner)
        .param("id", id)
        .query(String.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("provider"));
  }
}
