package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ProductAccessRevocation;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.List;
import java.util.UUID;

/**
 * Coordinates access revocation under the §5.4 lock order. Product-only schedules and share edges
 * are changed in the same transaction as the platform archive/disable write; hints are after-commit
 * notifications. Unit compositions without ChatSpace do not register this port, but production Web
 * composition must register it whenever ChatSpace is enabled.
 */
@Component
public class ChatSpaceRevocations implements ProductAccessRevocation {
  private static final String SCHEDULE_WORK_TYPE = "SCHEDULE";
  private static final String ACCESS_TOPIC = "chat_space_access";

  private final JdbcClient jdbc;
  private final StudioUserLock users;
  private final ChatSpaceDirectoryInputs assets;
  private final DurableWorkStore scheduleWork;
  private final NotificationBus notifications;

  public ChatSpaceRevocations(
      JdbcClient jdbc,
      StudioUserLock users,
      ChatSpaceDirectoryInputs assets,
      PlatformTransactionManager transactions,
      NotificationBus notifications) {
    this.jdbc = jdbc;
    this.users = users;
    this.assets = assets;
    this.notifications = notifications;
    this.scheduleWork = new DurableWorkStore(SCHEDULE_WORK_TYPE, jdbc, transactions, notifications);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void archiveAsset(UUID ownerId, AssetKind kind, UUID assetId, Runnable archiveWrite) {
    users.acquire(ownerId);
    List<UUID> spaces = discoverArchiveSpaces(kind, assetId);
    lockSpaces(spaces);
    requireStableScope(spaces, discoverArchiveSpaces(kind, assetId));

    // The callback takes the asset row lock and performs the successful archive write only after
    // owner and all affected-space locks are held.
    archiveWrite.run();
    deleteShare(kind, assetId);

    List<UUID> schedules = lockArchiveSchedules(kind, assetId);
    suspend(schedules);
    notifications.publish(ACCESS_TOPIC, "archive:" + assetType(kind) + ":" + assetId);
    publishChanged(spaces);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void disableAccount(UUID userId, Runnable disableWrite) {
    users.acquire(userId);
    List<UUID> environments = assets.ownedEnvironments(userId);
    List<UUID> agents = assets.ownedAgents(userId);
    List<UUID> spaces = discoverAccountSpaces(userId, environments, agents);
    lockSpaces(spaces);
    List<UUID> currentEnvironments = assets.ownedEnvironments(userId);
    List<UUID> currentAgents = assets.ownedAgents(userId);
    requireStableScope(spaces, discoverAccountSpaces(userId, currentEnvironments, currentAgents));
    if (!environments.equals(currentEnvironments) || !agents.equals(currentAgents)) {
      throw scopeConflict();
    }

    List<UUID> schedules = lockAccountSchedules(userId, environments, agents);
    disableWrite.run();
    suspend(schedules);
    notifications.publish(ACCESS_TOPIC, "disabled:" + userId);
    publishChanged(spaces);
  }

  /** Caller holds the exclusive space lock; share IDs must be captured before member cascade. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void removedMember(
      UUID spaceId, UUID memberId, List<UUID> environments, List<UUID> agents) {
    StringBuilder sql =
        new StringBuilder(
            "select s.id from chat_space_schedule s "
                + "where s.chat_space_id=:space and s.enabled and (s.owner_user_id=:member");
    if (!environments.isEmpty()) {
      sql.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id"
              + " and i.environment_id in (:environments))");
    }
    if (!agents.isEmpty()) {
      sql.append(" or s.agent_id in (:agents)");
    }
    sql.append(") order by s.id for update of s");

    var query = jdbc.sql(sql.toString()).param("space", spaceId).param("member", memberId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    suspend(query.query(UUID.class).list());
    notifications.publish(ACCESS_TOPIC, spaceId + ":member:" + memberId);
  }

  /** Caller holds the exclusive space lock and has deleted the selected sharing row. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void unshared(UUID spaceId, boolean environment, UUID assetId, UUID ownerId) {
    String dependency =
        environment
            ? "(s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset))"
            : "s.agent_id=:asset";
    List<UUID> schedules =
        jdbc.sql(
                "select s.id from chat_space_schedule s where s.chat_space_id=:space"
                    + " and s.enabled and s.owner_user_id<>:owner and "
                    + dependency
                    + " order by s.id for update of s")
            .param("space", spaceId)
            .param("owner", ownerId)
            .param("asset", assetId)
            .query(UUID.class)
            .list();
    suspend(schedules);
    notifications.publish(
        ACCESS_TOPIC, spaceId + (environment ? ":environment:" : ":agent:") + assetId);
  }

  private List<UUID> discoverArchiveSpaces(AssetKind kind, UUID assetId) {
    String relation = kind == AssetKind.ENVIRONMENT ? "chat_space_environment" : "chat_space_agent";
    String dependency =
        kind == AssetKind.ENVIRONMENT
            ? "s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset)"
            : "s.agent_id=:asset";
    return jdbc.sql(
            "select distinct space_id from ("
                + "select chat_space_id as space_id from "
                + relation
                + " where "
                + (kind == AssetKind.ENVIRONMENT ? "environment_id" : "agent_id")
                + "=:asset"
                + " union select s.chat_space_id as space_id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ")) affected order by space_id")
        .param("asset", assetId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> lockArchiveSchedules(AssetKind kind, UUID assetId) {
    String dependency =
        kind == AssetKind.ENVIRONMENT
            ? "s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset)"
            : "s.agent_id=:asset";
    return jdbc.sql(
            "select s.id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ") order by s.id for update of s")
        .param("asset", assetId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> discoverAccountSpaces(
      UUID userId, List<UUID> environments, List<UUID> agents) {
    StringBuilder conditions = new StringBuilder("s.enabled and (s.owner_user_id=:user");
    if (!environments.isEmpty()) {
      conditions.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id and i.environment_id in (:environments))");
    }
    if (!agents.isEmpty()) {
      conditions.append(" or s.agent_id in (:agents)");
    }
    conditions.append(")");
    var query =
        jdbc.sql(
                "select distinct space_id from ("
                    + "select chat_space_id as space_id from chat_space_member where user_id=:user"
                    + (environments.isEmpty()
                        ? ""
                        : " union select chat_space_id as space_id from chat_space_environment where environment_id in (:environments)")
                    + (agents.isEmpty()
                        ? ""
                        : " union select chat_space_id as space_id from chat_space_agent where agent_id in (:agents)")
                    + " union select s.chat_space_id as space_id from chat_space_schedule s where "
                    + conditions
                    + ") affected order by space_id")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    return query.query(UUID.class).list();
  }

  private List<UUID> lockAccountSchedules(UUID userId, List<UUID> environments, List<UUID> agents) {
    StringBuilder conditions = new StringBuilder("(s.owner_user_id=:user");
    if (!environments.isEmpty()) {
      conditions.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id and i.environment_id in (:environments))");
    }
    if (!agents.isEmpty()) {
      conditions.append(" or s.agent_id in (:agents)");
    }
    conditions.append(")");
    var query =
        jdbc.sql(
                "select s.id from chat_space_schedule s where s.enabled and "
                    + conditions
                    + " order by s.id for update of s")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    return query.query(UUID.class).list();
  }

  private void lockSpaces(List<UUID> spaceIds) {
    if (!spaceIds.isEmpty()) {
      List<UUID> locked =
          jdbc.sql("select id from chat_space where id in (:ids) order by id for update")
              .param("ids", spaceIds)
              .query(UUID.class)
              .list();
      if (!locked.equals(spaceIds)) {
        throw scopeConflict();
      }
    }
  }

  private static void requireStableScope(List<UUID> locked, List<UUID> current) {
    if (!locked.containsAll(current)) {
      throw scopeConflict();
    }
  }

  private void deleteShare(AssetKind kind, UUID assetId) {
    String table = kind == AssetKind.ENVIRONMENT ? "chat_space_environment" : "chat_space_agent";
    String column = kind == AssetKind.ENVIRONMENT ? "environment_id" : "agent_id";
    jdbc.sql("delete from " + table + " where " + column + "=:asset")
        .param("asset", assetId)
        .update();
  }

  private void publishChanged(List<UUID> spaces) {
    for (UUID spaceId : spaces) {
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, spaceId.toString());
    }
  }

  private static String assetType(AssetKind kind) {
    return kind == AssetKind.ENVIRONMENT ? "environment" : "agent";
  }

  private static RuntimeException scopeConflict() {
    return DomainException.conflict(
        "REVOCATION_SCOPE_CHANGED",
        "Access dependencies changed while revoking; retry the request");
  }

  private void suspend(List<UUID> scheduleIds) {
    for (UUID scheduleId : scheduleIds) {
      jdbc.sql(
              "update chat_space_schedule set enabled=false, version=version+1 where id=:id and enabled")
          .param("id", scheduleId)
          .update();
      scheduleWork.delete(scheduleId);
    }
  }
}
