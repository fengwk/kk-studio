package fun.fengwk.kkstudio.workspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.AccountScheduleSuspension;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.List;
import java.util.UUID;

/** Suspends enabled schedules when their execution account or workspace membership is revoked. */
@Service
public class WorkspaceScheduleSuspension implements AccountScheduleSuspension {
  private final JdbcClient jdbc;
  private final DurableWorkStore work;

  public WorkspaceScheduleSuspension(
      JdbcClient jdbc, PlatformTransactionManager transactions, NotificationBus notificationBus) {
    this.jdbc = jdbc;
    this.work =
        new DurableWorkStore(WorkspaceSchedules.WORK_TYPE, jdbc, transactions, notificationBus);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void suspend(UUID userId) {
    List<UUID> workspaces =
        jdbc.sql(
                "select w.id from workspace w where exists (select 1 from workspace_schedule s where s.workspace_id=w.id and s.run_as_user_id=:user and s.enabled) order by w.id for update")
            .param("user", userId)
            .query(UUID.class)
            .list();
    if (workspaces.isEmpty()) {
      return;
    }
    List<Schedule> schedules =
        jdbc.sql(
                "select id,workspace_id from workspace_schedule where run_as_user_id=:user and enabled and workspace_id in (:workspaces) order by id for update")
            .param("user", userId)
            .param("workspaces", workspaces)
            .query(
                (row, index) ->
                    new Schedule(
                        row.getObject("id", UUID.class), row.getObject("workspace_id", UUID.class)))
            .list();
    suspendLocked(schedules);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void suspendInWorkspace(UUID workspaceId, UUID userId) {
    List<Schedule> schedules =
        jdbc.sql(
                "select id,workspace_id from workspace_schedule where workspace_id=:workspace and run_as_user_id=:user and enabled order by id for update")
            .param("workspace", workspaceId)
            .param("user", userId)
            .query((row, index) -> new Schedule(row.getObject("id", UUID.class), workspaceId))
            .list();
    suspendLocked(schedules);
  }

  private void suspendLocked(List<Schedule> schedules) {
    for (Schedule schedule : schedules) {
      jdbc.sql("update workspace_schedule set enabled=false,version=version+1 where id=:id")
          .param("id", schedule.id())
          .update();
      work.delete(schedule.id());
      WorkspaceNotifications.schedules(jdbc, schedule.workspaceId(), schedule.id());
    }
  }

  private record Schedule(UUID id, UUID workspaceId) {}
}
