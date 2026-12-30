package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;

import java.util.List;

@Service
public class ChatSpaceShares {
  private final JdbcClient jdbc;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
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
      NotificationBus notifications,
      SpaceRelations relations) {
    this.jdbc = jdbc;
    this.spaces = spaces;
    this.relations = relations;
    this.environments = environments;
    this.agents = agents;
    this.revocations = revocations;
    this.notifications = notifications;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Long> sharedEnvironments(Long actor, Long space) {
    spaces.requireMember(actor, space);
    return jdbc.sql(
            "select environment_id from chat_space_environment where space_id = :space order by environment_id")
        .param("space", space)
        .query(Long.class)
        .list();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Long> sharedAgents(Long actor, Long space) {
    spaces.requireMember(actor, space);
    return relations.sharedAgentIdsInSpace(space);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void share(Long actor, Long space, AssetKind kind, Long asset) {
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
  public void unshare(Long actor, Long space, AssetKind kind, Long asset) {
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
