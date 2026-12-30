package fun.fengwk.kkstudio.chatspace;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PlatformAccountEnabledEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.skill.EnvironmentSkillRefresh.SharingChanged;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.List;

/** ChatSpace access refresh and permanent schedule revocation. */
@Component
public class ChatSpaceRevocations {
  private static final String SCHEDULE_WORK_TYPE = "SCHEDULE";
  private static final String ACCESS_TOPIC = "chat_space_access";

  private final JdbcClient jdbc;
  private final SpaceDirectoryInputs assets;
  private final DurableWorkStore scheduleWork;
  private final NotificationBus notifications;
  private final ApplicationEventPublisher events;
  private final PostCommitDispatcher dispatcher;
  private final TransactionTemplate transactions;

  public ChatSpaceRevocations(
      JdbcClient jdbc,
      SpaceDirectoryInputs assets,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      ApplicationEventPublisher events,
      PostCommitDispatcher dispatcher) {
    this.jdbc = jdbc;
    this.assets = assets;
    this.notifications = notifications;
    this.events = events;
    this.dispatcher = dispatcher;
    this.transactions = new TransactionTemplate(transactions);
    this.scheduleWork = new DurableWorkStore(SCHEDULE_WORK_TYPE, jdbc, transactions, notifications);
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onAssetUnavailable(PlatformAccessRevokedEvent.AssetUnavailable event) {
    submit("ChatSpace.onAssetUnavailable", () -> revokeAsset(event, false));
  }

  @Transactional
  public void reconcileAsset(PlatformAccessRevokedEvent.AssetUnavailable event) {
    revokeAsset(event, true);
  }

  private void revokeAsset(
      PlatformAccessRevokedEvent.AssetUnavailable event, boolean reconciliation) {
    boolean environment = event.type() == AssetType.ENVIRONMENT;
    List<Long> spaces = discoverAssetSpaces(event.ownerId(), environment, event.assetId());
    int deleted = deleteShare(environment, event.assetId());
    List<Long> schedules = lockAssetSchedules(environment, event.assetId());
    // Another node or the post-commit listener may already have removed every dependency.
    if (reconciliation && deleted == 0 && schedules.isEmpty()) {
      return;
    }
    suspend(schedules);
    notifications.publish(
        ACCESS_TOPIC, "delete:" + (environment ? "environment" : "agent") + ":" + event.assetId());
    publishChanged(spaces);
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onAgentDelegationRemoved(PlatformAccessRevokedEvent.AgentDelegationRemoved event) {
    submit(
        "ChatSpace.onAgentDelegationRemoved",
        () -> {
          List<Long> spaces = discoverAssetSpaces(event.ownerId(), false, event.parentAgentId());
          notifications.publish(ACCESS_TOPIC, "agent-delegation:" + event.parentAgentId());
          publishChanged(spaces);
        });
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onUserDisabled(PlatformAccessRevokedEvent.UserDisabled event) {
    submit(
        "ChatSpace.onUserDisabled",
        () -> {
          Long userId = event.userId();
          notifications.publish(ACCESS_TOPIC, "disabled:" + userId);
          publishChanged(discoverAccountSpaces(userId));
        });
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onUserEnabled(PlatformAccountEnabledEvent event) {
    submit("ChatSpace.onUserEnabled", () -> publishChanged(discoverAccountSpaces(event.userId())));
  }

  private void submit(String listener, Runnable action) {
    dispatcher.submit(listener, () -> transactions.executeWithoutResult(status -> action.run()));
  }

  void sharingChanged(Long spaceId) {
    events.publishEvent(new SharingChanged(spaceId));
  }

  /** Caller holds the single space lock; share IDs must be captured before member cascade. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void removedMember(
      Long spaceId, Long memberId, List<Long> environments, List<Long> agents) {
    StringBuilder sql =
        new StringBuilder(
            "select s.id from chat_space_schedule s "
                + "where s.space_id=:space and s.enabled and (s.owner_user_id=:member");
    if (!environments.isEmpty()) {
      sql.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_session i where i.space_id=s.space_id"
              + " and i.session_id=s.session_id"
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
    suspend(query.query(Long.class).list());
    notifications.publish(ACCESS_TOPIC, spaceId + ":member:" + memberId);
    events.publishEvent(
        new PlatformAccessRevokedEvent.ScopeAccessChanged(
            spaceId, memberId, memberId, agents, environments));
  }

  /** Caller holds the single space lock and has deleted the selected sharing row. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void unshared(Long spaceId, boolean environment, Long assetId, Long ownerId) {
    String dependency = assetDependency(environment);
    List<Long> schedules =
        jdbc.sql(
                "select s.id from chat_space_schedule s where s.space_id=:space"
                    + " and s.enabled and s.owner_user_id<>:owner and "
                    + dependency
                    + " order by s.id for update of s")
            .param("space", spaceId)
            .param("owner", ownerId)
            .param("asset", assetId)
            .query(Long.class)
            .list();
    suspend(schedules);
    notifications.publish(
        ACCESS_TOPIC, spaceId + (environment ? ":environment:" : ":agent:") + assetId);
    events.publishEvent(
        new PlatformAccessRevokedEvent.ScopeAccessChanged(
            spaceId,
            null,
            ownerId,
            environment ? List.of() : List.of(assetId),
            environment ? List.of(assetId) : List.of()));
  }

  private List<Long> discoverAssetSpaces(Long ownerId, boolean environment, Long assetId) {
    String relation = environment ? "chat_space_environment" : "chat_space_agent";
    String dependency = assetDependency(environment);
    return jdbc.sql(
            "select distinct space_id from ("
                + "select space_id as space_id from "
                + relation
                + " where "
                + (environment ? "environment_id" : "agent_id")
                + "=:asset"
                + " union select space_id from chat_space_member where user_id=:owner"
                + (environment
                    ? " union select space_id from chat_space_session where environment_id=:asset"
                    : "")
                + " union select s.space_id as space_id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ")) affected order by space_id")
        .param("asset", assetId)
        .param("owner", ownerId)
        .query(Long.class)
        .list();
  }

  private static String assetDependency(boolean environment) {
    return environment
        ? "(s.environment_id=:asset or exists (select 1 from chat_space_session i"
            + " where i.space_id=s.space_id and i.session_id=s.session_id"
            + " and i.environment_id=:asset))"
        : "s.agent_id=:asset";
  }

  private List<Long> lockAssetSchedules(boolean environment, Long assetId) {
    String dependency = assetDependency(environment);
    return jdbc.sql(
            "select s.id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ") order by s.id for update of s")
        .param("asset", assetId)
        .query(Long.class)
        .list();
  }

  private List<Long> discoverAccountSpaces(Long userId) {
    // Both share tables require membership. Only placements can outlive that membership.
    List<Long> environments = assets.ownedEnvironments(userId);
    var query =
        jdbc.sql(
                "select space_id from chat_space_member where user_id=:user"
                    + (environments.isEmpty()
                        ? ""
                        : " union select space_id from chat_space_session where environment_id in (:environments)")
                    + " order by space_id")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    return query.query(Long.class).list();
  }

  private int deleteShare(boolean environment, Long assetId) {
    String table = environment ? "chat_space_environment" : "chat_space_agent";
    String column = environment ? "environment_id" : "agent_id";
    return jdbc.sql("delete from " + table + " where " + column + "=:asset")
        .param("asset", assetId)
        .update();
  }

  private void publishChanged(List<Long> spaces) {
    for (Long spaceId : spaces) {
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, spaceId.toString());
    }
  }

  private void suspend(List<Long> scheduleIds) {
    for (Long scheduleId : scheduleIds) {
      jdbc.sql(
              "update chat_space_schedule set updated_at = current_timestamp, enabled=false, version=version+1 where id=:id and enabled")
          .param("id", scheduleId)
          .update();
      scheduleWork.delete(scheduleId);
    }
  }
}
