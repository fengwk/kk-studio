package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Read-only platform projections for the space directory. No configuration or secrets. */
@Component
public class SpaceDirectoryInputs {
  public record User(UUID id, String username) {}

  public record Environment(UUID id, String name, UUID ownerId) {}

  private final JdbcClient jdbc;

  public SpaceDirectoryInputs(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public List<User> enabledUsers() {
    return jdbc.sql(
            "select id, username from studio_user where disabled_at is null order by username, id")
        .query(User.class)
        .list();
  }

  /** Reads id and username for specific accounts regardless of disabled state. */
  public List<User> usersByIds(Collection<UUID> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    return jdbc.sql("select id, username from studio_user where id in (:ids) order by username, id")
        .param("ids", ids)
        .query(User.class)
        .list();
  }

  private static final String AVAILABLE_ENVIRONMENTS =
      """
      select e.id, e.name, e.owner_user_id as owner_id
      from environment e join studio_user u on u.id = e.owner_user_id
      where e.deleted_at is null and u.disabled_at is null
      """;

  // Internal candidates only; callers must filter against current space shares before projecting.
  List<Environment> environmentCandidates() {
    return jdbc.sql(AVAILABLE_ENVIRONMENTS + " order by e.name, e.id")
        .query(Environment.class)
        .list();
  }

  public List<Environment> environments(UUID actor, List<UUID> sharedIds) {
    var query =
        jdbc.sql(
                AVAILABLE_ENVIRONMENTS
                    + " and (e.owner_user_id = :actor"
                    + (sharedIds.isEmpty() ? "" : " or e.id in (:shared)")
                    + ") order by e.name, e.id")
            .param("actor", actor);
    if (!sharedIds.isEmpty()) {
      query = query.param("shared", sharedIds);
    }
    return query.query(Environment.class).list();
  }

  public List<AgentSharedProjection.Key> agentCandidates(UUID actor, List<UUID> sharedIds) {
    var query =
        jdbc.sql(
                """
                select a.id, a.owner_user_id as owner_id from agent a
                join studio_user u on u.id = a.owner_user_id
                where a.deleted_at is null and u.disabled_at is null
                  and (a.owner_user_id = :actor
                """
                    + (sharedIds.isEmpty() ? ")" : " or a.id in (:shared))")
                    + " order by a.name, a.id")
            .param("actor", actor);
    if (!sharedIds.isEmpty()) {
      query = query.param("shared", sharedIds);
    }
    return query.query(AgentSharedProjection.Key.class).list();
  }

  /** Keyset page of the actor's own active Agents; candidates are already space-authorized. */
  public List<AgentSharedProjection.Key> ownedAgentPage(
      UUID actor, @Nullable UUID after, int limit) {
    return jdbc.sql(
            "select a.owner_user_id as owner_id, a.id from agent a"
                + " join studio_user u on u.id = a.owner_user_id"
                + " where a.owner_user_id = :actor and a.deleted_at is null and u.disabled_at is null"
                + " and (cast(:after as uuid) is null or a.id > cast(:after as uuid))"
                + " order by a.id limit :limit")
        .param("actor", actor)
        .param("after", after)
        .param("limit", limit)
        .query(AgentSharedProjection.Key.class)
        .list();
  }

  /** Batch-checks shared candidate owner pairs against active, owner-enabled Agents. */
  public Set<AgentSharedProjection.Key> activeAgentKeys(
      List<AgentSharedProjection.Key> candidates) {
    if (candidates.isEmpty()) {
      return Set.of();
    }
    Set<AgentSharedProjection.Key> requested = Set.copyOf(candidates);
    List<UUID> ids = requested.stream().map(AgentSharedProjection.Key::id).distinct().toList();
    return jdbc
        .sql(
            "select a.owner_user_id as owner_id, a.id from agent a"
                + " join studio_user u on u.id = a.owner_user_id"
                + " where a.deleted_at is null and u.disabled_at is null and a.id in (:ids)")
        .param("ids", ids)
        .query(AgentSharedProjection.Key.class)
        .list()
        .stream()
        .filter(requested::contains)
        .collect(Collectors.toSet());
  }

  public List<UUID> ownedEnvironments(UUID owner) {
    return jdbc.sql("select id from environment where owner_user_id = :owner order by id")
        .param("owner", owner)
        .query(UUID.class)
        .list();
  }
}
