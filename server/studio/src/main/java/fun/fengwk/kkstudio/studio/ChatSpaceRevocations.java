package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.context.event.EventListener;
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
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PlatformAccountEnabledEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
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
  private final AgentAccessQuery agents;
  private final EnvironmentAccessQuery environments;
  private final PostCommitDispatcher dispatcher;
  private final TransactionTemplate transactions;

  public ChatSpaceRevocations(
      JdbcClient jdbc,
      SpaceDirectoryInputs assets,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      AgentAccessQuery agents,
      EnvironmentAccessQuery environments,
      PostCommitDispatcher dispatcher) {
    this.jdbc = jdbc;
    this.assets = assets;
    this.notifications = notifications;
    this.agents = agents;
    this.environments = environments;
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
    List<Dependency> schedules = lockAssetSchedules(environment, event.assetId(), null);
    if ((reconciliation && schedules.isEmpty())
        || assets.deletedAssets(event.type(), List.of(event.assetId())).isEmpty()) {
      return;
    }
    suspend(schedules);
    notifications.publish(
        ACCESS_TOPIC, "delete:" + (environment ? "environment" : "agent") + ":" + event.assetId());
    publishChanged(discoverAccountSpaces(event.ownerId()));
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onDirectShareRevoked(DirectShareRevoked event) {
    submit(
        "ChatSpace.onDirectShareRevoked",
        () -> {
          boolean environment = event.type() == AssetType.ENVIRONMENT;
          var rows = lockAssetSchedules(environment, event.assetId(), event.userId());
          // A direct grant never qualifies a personal schedule. Check current ownership, not
          // the owner in a potentially delayed event, before pausing the recipient's rows.
          if (!rows.isEmpty()) {
            var ids = List.of(event.assetId());
            var owners = environment ? environments.activeOwners(ids) : agents.activeOwners(ids);
            if (!event.userId().equals(owners.get(event.assetId()))) {
              suspend(rows);
            }
          }
          // Platform already publishes the space_access hint for direct grant changes.
          publishChanged(memberSpaces(event.userId()));
        });
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onAgentDelegationRemoved(PlatformAccessRevokedEvent.AgentDelegationRemoved event) {
    submit(
        "ChatSpace.onAgentDelegationRemoved",
        () -> {
          notifications.publish(ACCESS_TOPIC, "agent-delegation:" + event.parentAgentId());
          publishChanged(memberSpaces(event.ownerId()));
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

  /** Caller holds the space lock and has removed the member. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void removedMember(Long spaceId, Long memberId) {
    suspend(
        jdbc.sql(
                """
        select s.id,c.owner_user_id from schedule s join schedule_creation c on c.schedule_id=s.id
        left join space_folder f on f.id=s.folder_id
        left join space_session p on p.session_id=s.session_id
        where c.owner_user_id=:member and s.enabled and coalesce(s.root_space_id,f.space_id,p.space_id)=:space
        order by s.id for update of s
        """)
            .param("member", memberId)
            .param("space", spaceId)
            .query(Dependency.class)
            .list());
    notifications.publish(ACCESS_TOPIC, spaceId + ":member:" + memberId);
  }

  private List<Long> memberSpaces(Long userId) {
    return jdbc.sql("select space_id from space_member where user_id=:user order by space_id")
        .param("user", userId)
        .query(Long.class)
        .list();
  }

  private static String assetDependency(boolean environment) {
    return environment
        ? "(s.environment_id=:asset or exists (select 1 from space_session p"
            + " where p.session_id=s.session_id"
            + " and p.environment_id=:asset))"
        : "s.agent_id=:asset";
  }

  private List<Dependency> lockAssetSchedules(
      boolean environment, Long assetId, @Nullable Long recipient) {
    var query =
        jdbc.sql(
                "select s.id,c.owner_user_id from schedule s join schedule_creation c on c.schedule_id=s.id where s.enabled and "
                    + assetDependency(environment)
                    + (recipient == null ? "" : " and c.owner_user_id=:recipient")
                    + " order by s.id for update of s")
            .param("asset", assetId);
    if (recipient != null) {
      query = query.param("recipient", recipient);
    }
    return query.query(Dependency.class).list();
  }

  private List<Long> discoverAccountSpaces(Long userId) {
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

  private void publishChanged(List<Long> spaces) {
    for (Long spaceId : spaces) {
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, spaceId.toString());
    }
  }

  /** Synchronous: drop references before the publisher deletes the locked target. */
  @EventListener
  @Transactional(propagation = Propagation.MANDATORY)
  public void onSpaceTargetDeleting(SpaceTargetDeleting event) {
    if (event.folderId() == null) {
      detach("root_space_id", event.spaceId());
    } else {
      detach("folder_id", event.folderId());
    }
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
              "update schedule set enabled=false,root_space_id=null,folder_id=null,session_id=null,thread_id=null,version=version+1,updated_at=current_timestamp where id=:id")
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
