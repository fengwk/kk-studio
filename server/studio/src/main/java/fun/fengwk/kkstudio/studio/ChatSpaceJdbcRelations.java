package fun.fengwk.kkstudio.studio;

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
    return jdbc.sql("select title from space where id = :space")
        .param("space", spaceId)
        .query(String.class)
        .optional();
  }

  @Override
  public Set<Member> memberships(Set<Member> keys) {
    if (keys.isEmpty()) {
      return Set.of();
    }
    var requested = List.copyOf(keys);
    return jdbc
        .sql(
            """
        select m.space_id, m.user_id from space_member m
        join unnest(?, ?) k(space_id,user_id) using(space_id,user_id)
        """)
        .params(
            new SqlArrayValue("bigint", requested.stream().map(Member::space).toArray()),
            new SqlArrayValue("bigint", requested.stream().map(Member::user).toArray()))
        .query((rs, row) -> new Member(rs.getLong(1), rs.getLong(2)))
        .list()
        .stream()
        .collect(Collectors.toSet());
  }

  @Override
  public boolean membership(Long spaceId, Long userId) {
    return member(spaceId, userId, "");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockMembership(Long spaceId, Long userId, boolean exclusiveSpace) {
    boolean locked =
        jdbc.sql(
                "select id from space where id = :space"
                    + (exclusiveSpace ? " for update" : " for share"))
            .param("space", spaceId)
            .query(Long.class)
            .optional()
            .isPresent();
    return locked && member(spaceId, userId, " for share");
  }

  private boolean member(Long spaceId, Long userId, String lock) {
    return jdbc.sql(
            "select user_id from space_member where space_id = :space and user_id = :user" + lock)
        .param("space", spaceId)
        .param("user", userId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  @Override
  public boolean isOwner(Long spaceId, Long userId) {
    return jdbc.sql("select owner_user_id = ? from space where id = ?")
        .params(userId, spaceId)
        .query(Boolean.class)
        .optional()
        .orElse(false);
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
            from space_session i
            join space_member m on m.space_id = i.space_id and m.user_id = :actor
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
                "select session_id from space_session where space_id = :space and session_id = :session for share")
            .param("session", sessionId)
            .param("space", spaceId)
            .query(Long.class)
            .optional()
            .isPresent();
    return locked ? placement(sessionId) : Optional.empty();
  }

  private static final String PLACEMENT =
      """
      select i.space_id, i.environment_id, i.cwd from space_session i
      where i.session_id = :session
      """;
}
