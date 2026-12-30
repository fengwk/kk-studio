package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

import java.util.Collection;
import java.util.List;

/** Read-only platform projections for the space directory. No configuration or secrets. */
@Component
public class SpaceDirectoryInputs {
  public record User(Long id, String username) {}

  public record Environment(Long id, String name, Long ownerId) {}

  private final JdbcClient jdbc;

  public SpaceDirectoryInputs(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public List<User> enabledUsers() {
    return jdbc.sql(
            "select id, username from user_account where disabled_at is null order by username, id")
        .query(User.class)
        .list();
  }

  /** Reads id and username for specific accounts regardless of disabled state. */
  public List<User> usersByIds(Collection<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            "select id, username from user_account where id in (:ids) order by username, id")
        .param("ids", ids)
        .query(User.class)
        .list();
  }

  private static final String AVAILABLE_ENVIRONMENTS =
      """
      select e.id, e.name, e.owner_user_id as owner_id
      from environment e join user_account u on u.id = e.owner_user_id
      where e.deleted_at is null and u.disabled_at is null
      """;

  public List<Environment> environments(Long actor, List<Long> sharedIds) {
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

  public List<AgentSharedProjection.Key> agentCandidates(Long actor, List<Long> sharedIds) {
    var query =
        jdbc.sql(
                """
                select a.id, a.owner_user_id as owner_id from agent a
                join user_account u on u.id = a.owner_user_id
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

  public record DeletedAsset(Long id, Long ownerId) {}

  /** Only permanent deletions, never temporary account disablement. */
  public List<DeletedAsset> deletedAssets(AssetType type, Collection<Long> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    String table =
        switch (type) {
          case ENVIRONMENT -> "environment";
          case AGENT -> "agent";
        };
    return jdbc.sql(
            "select id, owner_user_id as owner_id from "
                + table
                + " where id in (:ids) and deleted_at is not null order by id")
        .param("ids", ids)
        .query(DeletedAsset.class)
        .list();
  }

  public List<Long> ownedEnvironments(Long owner) {
    return jdbc.sql("select id from environment where owner_user_id = :owner order by id")
        .param("owner", owner)
        .query(Long.class)
        .list();
  }
}
