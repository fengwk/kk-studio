package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Applies schedule-side effects for ChatSpace access revocation in the caller's locked transaction.
 *
 * <p>Callers must already hold the exclusive {@code chat_space} row lock. {@link #removedMember}
 * runs after the member's sharing rows have cascaded away; its environment and agent IDs therefore
 * must have been captured under that lock before the cascade. {@link #unshared} runs after deleting
 * the selected sharing row. Both methods lock every affected schedule in UUID order before touching
 * SCHEDULE Work, pause enabled schedules without deleting run history, and publish hints through
 * {@link NotificationBus} (which delivers only after commit). The {@code chat_space_access} payload
 * is bounded to three UUID/type fields: {@code <space UUID>:member:<member UUID>} for membership
 * revocation, or {@code <space UUID>:environment|agent:<asset UUID>} for unsharing. These hints
 * carry no business state; subscribers re-read authoritative state.
 */
@Component
public class ChatSpaceRevocations {

  private static final String SCHEDULE_WORK_TYPE = "SCHEDULE";
  private static final String ACCESS_TOPIC = "chat_space_access";

  private final JdbcClient jdbc;
  private final DurableWorkStore scheduleWork;
  private final NotificationBus notifications;

  public ChatSpaceRevocations(
      JdbcClient jdbc, PlatformTransactionManager transactions, NotificationBus notifications) {
    this.jdbc = jdbc;
    this.notifications = notifications;
    this.scheduleWork = new DurableWorkStore(SCHEDULE_WORK_TYPE, jdbc, transactions, notifications);
  }

  /**
   * Revokes the removed member's schedule dependencies after member-FK sharing cascades. The two
   * lists are the environment and agent share IDs captured before that cascade under the space
   * lock.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void removedMember(
      UUID spaceId, UUID memberId, List<UUID> environments, List<UUID> agents) {
    Objects.requireNonNull(spaceId, "spaceId");
    Objects.requireNonNull(memberId, "memberId");
    Objects.requireNonNull(environments, "environments");
    Objects.requireNonNull(agents, "agents");

    StringBuilder sql =
        new StringBuilder(
            "select s.id from chat_space_schedule s "
                + "where s.chat_space_id=:space and s.enabled and (s.owner_user_id=:member");
    if (!environments.isEmpty()) {
      sql.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i"
              + " where i.chat_space_id=s.chat_space_id"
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

  /** Revokes use of one shared asset; schedules owned by that asset's owner are not suspended. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void unshared(UUID spaceId, boolean environment, UUID assetId, UUID ownerId) {
    Objects.requireNonNull(spaceId, "spaceId");
    Objects.requireNonNull(assetId, "assetId");
    Objects.requireNonNull(ownerId, "ownerId");

    String dependency;
    if (environment) {
      dependency =
          "(s.environment_id=:asset or exists (select 1 from chat_space_item i"
              + " where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id and i.environment_id=:asset))";
    } else {
      dependency = "s.agent_id=:asset";
    }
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

  private void suspend(List<UUID> scheduleIds) {
    if (scheduleIds.isEmpty()) {
      return;
    }
    for (UUID scheduleId : scheduleIds) {
      jdbc.sql(
              "update chat_space_schedule set enabled=false, version=version+1"
                  + " where id=:id and enabled")
          .param("id", scheduleId)
          .update();
    }
    for (UUID scheduleId : scheduleIds) {
      scheduleWork.delete(scheduleId);
    }
  }
}
