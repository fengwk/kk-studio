package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;

import java.util.List;
import java.util.UUID;

@Service
public class ChatSpaceShares {
  private final JdbcClient jdbc;
  private final ChatSpaceService spaces;
  private final EnvironmentAccessQuery environments;
  private final AgentAccessQuery agents;
  private final ChatSpaceRevocations revocations;
  private final NotificationBus notifications;

  public ChatSpaceShares(
      JdbcClient jdbc,
      ChatSpaceService spaces,
      EnvironmentAccessQuery environments,
      AgentAccessQuery agents,
      ChatSpaceRevocations revocations,
      NotificationBus notifications) {
    this.jdbc = jdbc;
    this.spaces = spaces;
    this.environments = environments;
    this.agents = agents;
    this.revocations = revocations;
    this.notifications = notifications;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<UUID> sharedEnvironments(UUID actor, UUID space) {
    spaces.requireMember(actor, space);
    return sharedIds("chat_space_environment", "environment_id", space);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<UUID> sharedAgents(UUID actor, UUID space) {
    spaces.requireMember(actor, space);
    return sharedIds("chat_space_agent", "agent_id", space);
  }

  /** Bounded shared-Agent keyset page for current space; owner pairs carry shared_by_user_id. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<AgentSharedProjection.Key> sharedAgentPage(
      UUID actor, UUID space, @Nullable UUID after, int limit) {
    spaces.requireMember(actor, space);
    return jdbc.sql(
            "select shared_by_user_id as owner_id, agent_id as id from chat_space_agent"
                + " where space_id = :space"
                + " and (cast(:after as uuid) is null or agent_id > cast(:after as uuid))"
                + " order by agent_id limit :limit")
        .param("space", space)
        .param("after", after)
        .param("limit", limit)
        .query(AgentSharedProjection.Key.class)
        .list();
  }

  private List<UUID> sharedIds(String table, String column, UUID space) {
    return jdbc.sql(
            "select " + column + " from " + table + " where space_id = :space order by " + column)
        .param("space", space)
        .query(UUID.class)
        .list();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void share(UUID actor, UUID space, AssetKind kind, UUID asset) {
    spaces.lockMember(actor, space);
    // Only the Actor's assets are eligible. Do not lock another owner's asset with no owner lock.
    var discovered = kind == AssetKind.ENVIRONMENT ? environments.find(asset) : agents.find(asset);
    if (discovered.filter(candidate -> actor.equals(candidate.ownerUserId())).isEmpty()) {
      throw ChatSpaceService.notFound();
    }
    var state =
        (kind == AssetKind.ENVIRONMENT ? environments.lock(asset) : agents.lock(asset))
            .filter(candidate -> actor.equals(candidate.ownerUserId()))
            .orElseThrow(ChatSpaceService::notFound);
    if (state.deleted() || !state.ownerEnabled()) {
      throw DomainException.conflict("ASSET_UNAVAILABLE", "An unavailable asset cannot be shared");
    }
    if (jdbc.sql(
                "insert into "
                    + ChatSpaceJdbcRelations.shareTable(kind)
                    + " (space_id, "
                    + ChatSpaceJdbcRelations.assetColumn(kind)
                    + ", shared_by_user_id) values (:space, :asset, :actor) on conflict do nothing")
            .param("space", space)
            .param("asset", asset)
            .param("actor", actor)
            .update()
        != 0) {
      revocations.sharingChanged(space);
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, space.toString());
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void unshare(UUID actor, UUID space, AssetKind kind, UUID asset) {
    spaces.lockMember(actor, space);
    // No asset row lock is needed to remove the Actor's own sharing edge (ownership is an FK).
    if (jdbc.sql(
                "delete from "
                    + ChatSpaceJdbcRelations.shareTable(kind)
                    + " where space_id = :space and "
                    + ChatSpaceJdbcRelations.assetColumn(kind)
                    + " = :asset and shared_by_user_id = :actor")
            .param("space", space)
            .param("asset", asset)
            .param("actor", actor)
            .update()
        != 0) {
      revocations.unshared(space, kind == AssetKind.ENVIRONMENT, asset, actor);
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, space.toString());
    }
  }
}
