package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PlatformAccountEnabledEvent;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceDirectoryInputs;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * ChatSpace-scoped access revocation and reversible alarm parking/re-arming. Irreversible asset
 * deletion, member removal, and unsharing disable affected schedules to prevent silent
 * resurrection; reversible pauses (account disable, space archive) only park and re-arm rebuildable
 * {@code durable_work} alarms without mutating {@code chat_space_schedule.enabled}.
 */
@Component
public class ChatSpaceRevocations {
  private static final String SCHEDULE_WORK_TYPE = "SCHEDULE";
  private static final String ACCESS_TOPIC = "chat_space_access";

  private record RearmCandidate(
      UUID id,
      UUID chatSpaceId,
      UUID ownerUserId,
      UUID agentId,
      @Nullable UUID environmentId,
      String triggerJson,
      String timeZone) {}

  private final JdbcClient jdbc;
  private final ChatSpaceDirectoryInputs assets;
  private final ChatSpaceAccess access;
  private final DurableWorkStore scheduleWork;
  private final NotificationBus notifications;
  private final ApplicationEventPublisher events;

  public ChatSpaceRevocations(
      JdbcClient jdbc,
      ChatSpaceDirectoryInputs assets,
      ChatSpaceAccess access,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      ApplicationEventPublisher events) {
    this.jdbc = jdbc;
    this.assets = assets;
    this.access = access;
    this.notifications = notifications;
    this.events = events;
    this.scheduleWork = new DurableWorkStore(SCHEDULE_WORK_TYPE, jdbc, transactions, notifications);
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void onAssetUnavailable(PlatformAccessRevokedEvent.AssetUnavailable event) {
    boolean environment = event.type() == AssetType.ENVIRONMENT;
    List<UUID> spaces = discoverAssetSpaces(event.ownerId(), environment, event.assetId());
    deleteShare(environment, event.assetId());
    suspend(lockAssetSchedules(environment, event.assetId()));
    notifications.publish(
        ACCESS_TOPIC, "delete:" + (environment ? "environment" : "agent") + ":" + event.assetId());
    publishChanged(spaces);
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void onAgentDelegationRemoved(PlatformAccessRevokedEvent.AgentDelegationRemoved event) {
    List<UUID> spaces = discoverDelegationSpaces(event.ownerId(), event.parentAgentId());
    notifications.publish(ACCESS_TOPIC, "agent-delegation:" + event.parentAgentId());
    publishChanged(spaces);
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void onUserDisabled(PlatformAccessRevokedEvent.UserDisabled event) {
    UUID userId = event.userId();
    List<UUID> environments = assets.ownedEnvironments(userId);
    List<UUID> agents = assets.ownedAgents(userId);
    List<UUID> spaces = discoverAccountSpaces(userId, environments, agents);
    park(lockAccountSchedules(userId, environments, agents));
    notifications.publish(ACCESS_TOPIC, "disabled:" + userId);
    publishChanged(spaces);
  }

  @Order(20)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void onUserEnabled(PlatformAccountEnabledEvent event) {
    UUID userId = event.userId();
    List<UUID> environments = assets.ownedEnvironments(userId);
    List<UUID> agents = assets.ownedAgents(userId);
    List<UUID> spaces = discoverAccountSpaces(userId, environments, agents);
    Set<UUID> rearmed = rearm(lockRearmableAccountSchedules(userId, environments, agents));
    Set<UUID> changedSpaces = new LinkedHashSet<>(spaces);
    changedSpaces.addAll(rearmed);
    publishChanged(List.copyOf(changedSpaces));
  }

  /** Caller holds the exclusive space lock after setting {@code archived_at}. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void parkSpaceSchedules(UUID spaceId) {
    List<UUID> schedules =
        jdbc.sql(
                "select s.id from chat_space_schedule s where s.chat_space_id = :space"
                    + " and s.enabled order by s.id for update of s")
            .param("space", spaceId)
            .query(UUID.class)
            .list();
    park(schedules);
  }

  /** Caller holds the exclusive space lock after clearing {@code archived_at}. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void rearmSpaceSchedules(UUID spaceId) {
    List<RearmCandidate> candidates =
        jdbc.sql(
                """
                select s.id, s.chat_space_id, s.owner_user_id, s.agent_id,
                       coalesce(s.environment_id, i.environment_id) as environment_id,
                       s.trigger::text as trigger_json, s.time_zone
                from chat_space_schedule s
                left join chat_space_item i
                  on i.chat_space_id = s.chat_space_id
                 and i.harness_session_id = s.harness_session_id
                where s.chat_space_id = :space and s.enabled
                  and not exists (
                    select 1 from durable_work w
                    where w.target_type = 'SCHEDULE' and w.target_id = s.id
                  )
                order by s.id for update of s
                """)
            .param("space", spaceId)
            .query(RearmCandidate.class)
            .list();
    rearm(candidates);
  }

  /** Caller holds the single space lock; share IDs must be captured before member cascade. */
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
    events.publishEvent(
        new PlatformAccessRevokedEvent.ScopeAccessChanged(
            spaceId, memberId, memberId, agents, environments));
  }

  /** Caller holds the single space lock and has deleted the selected sharing row. */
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
    events.publishEvent(
        new PlatformAccessRevokedEvent.ScopeAccessChanged(
            spaceId,
            null,
            ownerId,
            environment ? List.of() : List.of(assetId),
            environment ? List.of(assetId) : List.of()));
  }

  private List<UUID> discoverAssetSpaces(UUID ownerId, boolean environment, UUID assetId) {
    String relation = environment ? "chat_space_environment" : "chat_space_agent";
    String dependency =
        environment
            ? "s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset)"
            : "s.agent_id=:asset";
    return jdbc.sql(
            "select distinct space_id from ("
                + "select chat_space_id as space_id from "
                + relation
                + " where "
                + (environment ? "environment_id" : "agent_id")
                + "=:asset"
                + " union select chat_space_id from chat_space_member where user_id=:owner"
                + (environment
                    ? " union select chat_space_id from chat_space_item where environment_id=:asset"
                    : "")
                + " union select s.chat_space_id as space_id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ")) affected order by space_id")
        .param("asset", assetId)
        .param("owner", ownerId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> discoverDelegationSpaces(UUID ownerId, UUID parentAgentId) {
    return jdbc.sql(
            "select distinct space_id from ("
                + "select chat_space_id as space_id from chat_space_member where user_id=:owner"
                + " union select chat_space_id from chat_space_agent where agent_id=:agent"
                + " union select chat_space_id as space_id from chat_space_schedule"
                + " where enabled and agent_id=:agent) affected order by space_id")
        .param("owner", ownerId)
        .param("agent", parentAgentId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> lockAssetSchedules(boolean environment, UUID assetId) {
    String dependency =
        environment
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
                        : " union select chat_space_id from chat_space_environment where environment_id in (:environments)"
                            + " union select chat_space_id from chat_space_item where environment_id in (:environments)")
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

  private void deleteShare(boolean environment, UUID assetId) {
    String table = environment ? "chat_space_environment" : "chat_space_agent";
    String column = environment ? "environment_id" : "agent_id";
    jdbc.sql("delete from " + table + " where " + column + "=:asset")
        .param("asset", assetId)
        .update();
  }

  private void publishChanged(List<UUID> spaces) {
    for (UUID spaceId : spaces) {
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, spaceId.toString());
    }
  }

  private List<RearmCandidate> lockRearmableAccountSchedules(
      UUID userId, List<UUID> environments, List<UUID> agents) {
    StringBuilder conditions = new StringBuilder("(s.owner_user_id=:user");
    if (!environments.isEmpty()) {
      conditions.append(
          " or s.environment_id in (:environments) or i.environment_id in (:environments)");
    }
    if (!agents.isEmpty()) {
      conditions.append(" or s.agent_id in (:agents)");
    }
    conditions.append(")");
    var query =
        jdbc.sql(
                "select s.id, s.chat_space_id, s.owner_user_id, s.agent_id,"
                    + " coalesce(s.environment_id, i.environment_id) as environment_id,"
                    + " s.trigger::text as trigger_json, s.time_zone"
                    + " from chat_space_schedule s"
                    + " join chat_space sp on sp.id = s.chat_space_id"
                    + " left join chat_space_item i"
                    + "   on i.chat_space_id = s.chat_space_id"
                    + "  and i.harness_session_id = s.harness_session_id"
                    + " where s.enabled and sp.archived_at is null"
                    + "   and not exists (select 1 from durable_work w"
                    + "     where w.target_type = 'SCHEDULE' and w.target_id = s.id)"
                    + "   and "
                    + conditions
                    + " order by s.id for update of s")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    return query.query(RearmCandidate.class).list();
  }

  private Set<UUID> rearm(List<RearmCandidate> candidates) {
    if (candidates.isEmpty()) {
      return Set.of();
    }
    Instant now =
        jdbc.sql("select statement_timestamp()").query(OffsetDateTime.class).single().toInstant();
    Set<UUID> rearmedSpaces = new LinkedHashSet<>();
    for (RearmCandidate candidate : candidates) {
      if (!access.canUseAssetsInTransaction(
          candidate.ownerUserId(),
          candidate.chatSpaceId(),
          candidate.agentId(),
          candidate.environmentId())) {
        continue;
      }
      ScheduleTriggerDTO trigger =
          StrictJson.standard()
              .read(candidate.triggerJson(), ScheduleTriggerDTO.class, "schedule trigger");
      List<Instant> nextTimes = ScheduleTiming.next(trigger, candidate.timeZone(), now, 1);
      if (!nextTimes.isEmpty()) {
        scheduleWork.requestAt(candidate.id(), nextTimes.getFirst());
        rearmedSpaces.add(candidate.chatSpaceId());
      }
    }
    return rearmedSpaces;
  }

  private void park(List<UUID> scheduleIds) {
    for (UUID scheduleId : scheduleIds) {
      scheduleWork.delete(scheduleId);
    }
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
