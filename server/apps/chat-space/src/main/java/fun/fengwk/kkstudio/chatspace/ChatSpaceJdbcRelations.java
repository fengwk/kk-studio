package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Repository
class ChatSpaceJdbcRelations implements SpaceRelations {
  private final JdbcClient jdbc;

  ChatSpaceJdbcRelations(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<String> title(Long spaceId) {
    return jdbc.sql("select title from chat_space where id = :space")
        .param("space", spaceId)
        .query(String.class)
        .optional();
  }

  @Override
  public Map<GrantKey, Long> grantEpochs(Set<GrantKey> keys) {
    var requested = List.copyOf(keys);
    return jdbc
        .sql(
            """
        with requested as (
          select * from unnest(:kinds, :spaces, :subjects) as k(kind, space, subject)
        )
        select k.*, m.authorization_epoch from requested k join chat_space_member m
          on k.kind='MEMBER' and (m.space_id,m.user_id)=(k.space,k.subject)
        union all
        select k.*, a.authorization_epoch from requested k join chat_space_agent a
          on k.kind='AGENT' and (a.space_id,a.agent_id)=(k.space,k.subject)
        union all
        select k.*, e.authorization_epoch from requested k join chat_space_environment e
          on k.kind='ENVIRONMENT' and (e.space_id,e.environment_id)=(k.space,k.subject)
        """)
        .param(
            "kinds",
            new SqlArrayValue("text", requested.stream().map(k -> k.kind().name()).toArray()))
        .param(
            "spaces",
            new SqlArrayValue("bigint", requested.stream().map(GrantKey::space).toArray()))
        .param(
            "subjects",
            new SqlArrayValue("bigint", requested.stream().map(GrantKey::subject).toArray()))
        .query(
            (rs, row) ->
                Map.entry(
                    new GrantKey(
                        GrantKind.valueOf(rs.getString(1)),
                        rs.getObject(2, Long.class),
                        rs.getObject(3, Long.class)),
                    rs.getLong(4)))
        .list()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  @Override
  public boolean isActive(Long spaceId) {
    return jdbc.sql("select archived_at is null from chat_space where id = :space")
        .param("space", spaceId)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  @Override
  public Optional<Role> membership(Long spaceId, Long userId) {
    return member(spaceId, userId, "");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Membership> lockMembership(Long spaceId, Long userId, boolean exclusiveSpace) {
    var archived =
        jdbc.sql(
                "select archived_at is not null from chat_space where id = :space"
                    + (exclusiveSpace ? " for update" : " for share"))
            .param("space", spaceId)
            .query(Boolean.class)
            .optional();
    if (archived.isEmpty()) {
      return Optional.empty();
    }
    return member(spaceId, userId, " for share").map(role -> new Membership(role, archived.get()));
  }

  private Optional<Role> member(Long spaceId, Long userId, String lock) {
    return jdbc.sql(
            "select role from chat_space_member where space_id = :space and user_id = :user" + lock)
        .param("space", spaceId)
        .param("user", userId)
        .query((rs, row) -> Role.valueOf(rs.getString(1)))
        .optional();
  }

  @Override
  public boolean shared(Long spaceId, AssetKind kind, Long assetId, Long ownerId) {
    return share(spaceId, kind, assetId, ownerId, "");
  }

  @Override
  public List<Long> environmentMembers(Long environmentId) {
    return jdbc.sql(
            """
        select distinct m.user_id from chat_space_environment e
        join chat_space s on s.id=e.space_id and s.archived_at is null
        join chat_space_member m on m.space_id=e.space_id
        where e.environment_id=:environment
        """)
        .param("environment", environmentId)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> memberEnvironments(Long memberId) {
    return jdbc.sql(
            """
        select distinct e.environment_id from chat_space_environment e
        join chat_space s on s.id=e.space_id and s.archived_at is null
        join chat_space_member m on m.space_id=e.space_id where m.user_id=:member
        """)
        .param("member", memberId)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> spaceMembers(Long spaceId) {
    return jdbc.sql("select user_id from chat_space_member where space_id=:space")
        .param("space", spaceId)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> sharedAgentIds(Long memberId) {
    return jdbc.sql(
            """
        select distinct a.agent_id from chat_space_agent a
        join chat_space s on s.id=a.space_id and s.archived_at is null
        join chat_space_member m on m.space_id=a.space_id
        where m.user_id=:member order by a.agent_id
        """)
        .param("member", memberId)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> sharedAgentIdsInSpace(Long spaceId) {
    return jdbc.sql(
            "select agent_id from chat_space_agent where space_id = :space order by agent_id")
        .param("space", spaceId)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> sharedAgentSpaceMembers(Long ownerId) {
    return jdbc.sql(
            """
        select distinct m.user_id from chat_space_agent a
        join chat_space s on s.id=a.space_id and s.archived_at is null
        join chat_space_member m on m.space_id=a.space_id
        where a.shared_by_user_id=:owner order by m.user_id
        """)
        .param("owner", ownerId)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> agentShareSpaceMembers(Collection<Long> agentIds) {
    if (agentIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select distinct m.user_id from chat_space_agent a
        join chat_space s on s.id=a.space_id and s.archived_at is null
        join chat_space_member m on m.space_id=a.space_id
        where a.agent_id in (:agents) order by m.user_id
        """)
        .param("agents", agentIds)
        .query(Long.class)
        .list();
  }

  @Override
  public int visibleSharedAgentCount(Long userId, Long agentId) {
    return jdbc.sql(
            "select count(distinct s.id)::int from chat_space_agent a"
                + " join chat_space s on s.id = a.space_id and s.archived_at is null"
                + " join chat_space_member m on m.space_id = s.id and m.user_id = :user"
                + " where a.agent_id = :agent and a.shared_by_user_id = :user")
        .param("user", userId)
        .param("agent", agentId)
        .query(Integer.class)
        .single();
  }

  @Override
  public List<Long> sharedAgentSpaceIds(Long userId, Long agentId) {
    return jdbc.sql(
            "select distinct a.space_id from chat_space_agent a"
                + " join chat_space s on s.id = a.space_id and s.archived_at is null"
                + " where a.agent_id = :agent and a.shared_by_user_id = :user order by a.space_id")
        .param("user", userId)
        .param("agent", agentId)
        .query(Long.class)
        .list();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockShare(Long spaceId, AssetKind kind, Long assetId, Long ownerId) {
    return share(spaceId, kind, assetId, ownerId, " for share");
  }

  private boolean share(Long spaceId, AssetKind kind, Long assetId, Long ownerId, String lock) {
    return jdbc.sql(
            "select shared_by_user_id from "
                + shareTable(kind)
                + " where space_id = :space and "
                + assetColumn(kind)
                + " = :asset and shared_by_user_id = :owner"
                + lock)
        .param("space", spaceId)
        .param("asset", assetId)
        .param("owner", ownerId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  @Override
  public Optional<Placement> placement(Long sessionId) {
    return jdbc.sql(PLACEMENT).param("session", sessionId).query(Placement.class).optional();
  }

  @Override
  public Map<Long, Placement> visiblePlacements(Long actor, Collection<Long> sessionIds) {
    return jdbc
        .sql(
            """
            select i.session_id, i.space_id, i.environment_id, i.cwd
            from chat_space_session i
            join chat_space_group g on g.id = i.group_id and g.kind <> 'TRASH'
            join chat_space_member m on m.space_id = i.space_id and m.user_id = :actor
            where i.session_id = any(:sessions)
            """)
        .param("actor", actor)
        .param("sessions", new SqlArrayValue("bigint", sessionIds.toArray()))
        .query(
            (rs, row) ->
                Map.entry(
                    rs.getObject("session_id", Long.class),
                    new Placement(
                        rs.getObject("space_id", Long.class),
                        rs.getObject("environment_id", Long.class),
                        rs.getString("cwd"))))
        .list()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Placement> lockPlacement(Long spaceId, Long sessionId) {
    boolean locked =
        jdbc.sql(
                "select session_id from chat_space_session where space_id = :space and session_id = :session for share")
            .param("session", sessionId)
            .param("space", spaceId)
            .query(Long.class)
            .optional()
            .isPresent();
    return locked ? placement(sessionId) : Optional.empty();
  }

  private static final String PLACEMENT =
      """
      select i.space_id, i.environment_id, i.cwd from chat_space_session i
      join chat_space_group g on g.id = i.group_id and g.kind <> 'TRASH'
      where i.session_id = :session
      """;

  static String shareTable(AssetKind kind) {
    return switch (kind) {
      case ENVIRONMENT -> "chat_space_environment";
      case AGENT -> "chat_space_agent";
    };
  }

  static String assetColumn(AssetKind kind) {
    return switch (kind) {
      case ENVIRONMENT -> "environment_id";
      case AGENT -> "agent_id";
    };
  }
}
