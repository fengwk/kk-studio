package fun.fengwk.kkstudio.studio;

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
  private static final String ACCESS_TOPIC = "space_access";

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
    List<Dependency> schedules = lockAssetSchedules(environment, event.assetId());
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
    suspend(
        jdbc.sql(
                """
        select s.id,c.owner_user_id from schedule s join schedule_creation c on c.schedule_id=s.id
        left join space_folder f on f.id=s.folder_id
        left join schedule_thread_placement i on i.thread_id=s.thread_id
        where c.owner_user_id=:member and s.enabled and coalesce(s.root_space_id,f.space_id,i.space_id)=:space
        order by s.id for update of s
        """)
            .param("member", memberId)
            .param("space", spaceId)
            .query(Dependency.class)
            .list());
    notifications.publish(ACCESS_TOPIC, spaceId + ":member:" + memberId);
    events.publishEvent(
        new PlatformAccessRevokedEvent.ScopeAccessChanged(
            spaceId, memberId, memberId, agents, environments));
  }

  /** Caller holds the single space lock and has deleted the selected sharing row. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void unshared(Long spaceId, boolean environment, Long assetId, Long ownerId) {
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
    String relation = environment ? "space_environment" : "space_agent";
    return jdbc.sql(
            "select distinct space_id from ("
                + "select space_id as space_id from "
                + relation
                + " where "
                + (environment ? "environment_id" : "agent_id")
                + "=:asset"
                + " union select space_id from space_member where user_id=:owner"
                + (environment
                    ? " union select space_id from space_session where environment_id=:asset"
                    : "")
                + ") affected order by space_id")
        .param("asset", assetId)
        .param("owner", ownerId)
        .query(Long.class)
        .list();
  }

  private static String assetDependency(boolean environment) {
    return environment
        ? "(s.environment_id=:asset or exists (select 1 from schedule_thread_placement i"
            + " where i.thread_id=s.thread_id"
            + " and i.environment_id=:asset))"
        : "s.agent_id=:asset";
  }

  private List<Dependency> lockAssetSchedules(boolean environment, Long assetId) {
    String dependency = assetDependency(environment);
    return jdbc.sql(
            "select s.id,c.owner_user_id from schedule s join schedule_creation c on c.schedule_id=s.id where s.enabled and ("
                + dependency
                + ") order by s.id for update of s")
        .param("asset", assetId)
        .query(Dependency.class)
        .list();
  }

  private List<Long> discoverAccountSpaces(Long userId) {
    // Both share tables require membership. Only placements can outlive that membership.
    List<Long> environments = assets.ownedEnvironments(userId);
    var query =
        jdbc.sql(
                "select space_id from space_member where user_id=:user"
                    + (environments.isEmpty()
                        ? ""
                        : " union select space_id from space_session where environment_id in (:environments)")
                    + " order by space_id")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    return query.query(Long.class).list();
  }

  private int deleteShare(boolean environment, Long assetId) {
    String table = environment ? "space_environment" : "space_agent";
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

  /** Caller holds the space structure lock, before deleting the referenced object. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void beforeSpaceDelete(Long spaceId) {
    detach("root_space_id", spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void beforeFolderDelete(Long folderId) {
    detach("folder_id", folderId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void beforeThreadDelete(Long threadId) {
    detach("thread_id", threadId);
  }

  private void detach(String column, Long targetId) {
    var rows =
        jdbc.sql(
                "select s.id,c.owner_user_id from schedule s join schedule_creation c on c.schedule_id=s.id where s."
                    + column
                    + "=:target order by s.id for update of s")
            .param("target", targetId)
            .query(Dependency.class)
            .list();
    for (var row : rows) {
      jdbc.sql(
              "update schedule set enabled=false,root_space_id=null,folder_id=null,thread_id=null,version=version+1,updated_at=current_timestamp where id=:id")
          .param("id", row.id())
          .update();
      scheduleWork.delete(row.id());
      ChatSpaceScheduleRules.changed(notifications, row.ownerUserId());
    }
  }

  private record Dependency(Long id, Long ownerUserId) {}

  private void suspend(List<Dependency> schedules) {
    for (var schedule : schedules) {
      jdbc.sql(
              "update schedule set updated_at = current_timestamp, enabled=false, version=version+1 where id=:id and enabled")
          .param("id", schedule.id())
          .update();
      scheduleWork.delete(schedule.id());
      ChatSpaceScheduleRules.changed(notifications, schedule.ownerUserId());
    }
  }
}
