package fun.fengwk.kkstudio.canvas.infra.function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.UUID;

/** ChatSpace 的成员撤权和账号停用通知只定位候选 Run，停止前重新读取当前资格。 */
@Component
class CanvasFunctionAccessNotifications {

  private static final String ACTIVE_TARGETS =
      """
      select n.canvas_id, r.node_id, r.request_id
      from canvas_function_run r join canvas_node n on n.id = r.node_id
      where r.status in ('READY', 'RUNNING')
      """;

  private final JdbcClient jdbc;
  private final CanvasFunctionRunTransactions transactions;

  CanvasFunctionAccessNotifications(
      JdbcClient jdbc, CanvasFunctionRunTransactions transactions, NotificationBus notifications) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    notifications.subscribe(
        "chat_space_access", this::accessChanged, () -> recheck(jdbc.sql(ACTIVE_TARGETS)));
  }

  private void accessChanged(String payload) {
    String[] parts = payload.split(":", -1);
    if (parts.length == 2 && parts[0].equals("disabled")) {
      recheckActor(UUID.fromString(parts[1]));
    } else if (parts.length == 3 && parts[1].equals("member")) {
      recheckActor(UUID.fromString(parts[2]));
    }
  }

  private void recheckActor(UUID actor) {
    recheck(jdbc.sql(ACTIVE_TARGETS + " and r.actor_user_id = :actor").param("actor", actor));
  }

  private void recheck(JdbcClient.StatementSpec query) {
    var targets =
        query
            .query(
                (row, index) ->
                    new Target(
                        row.getObject(1, UUID.class),
                        row.getObject(2, UUID.class),
                        row.getObject(3, UUID.class)))
            .list();
    for (Target target : targets) {
      transactions.stopIfRevoked(target.canvasId(), target.nodeId(), target.requestId());
    }
  }

  private record Target(UUID canvasId, UUID nodeId, UUID requestId) {}
}
