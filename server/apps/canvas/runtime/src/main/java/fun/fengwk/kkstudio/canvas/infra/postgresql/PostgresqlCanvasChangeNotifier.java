package fun.fengwk.kkstudio.canvas.infra.postgresql;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.canvas.notification.CanvasVersionNotifications;
import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.Objects;
import java.util.UUID;

/**
 * 在持久化事务内发送 Canvas revision 失效信号。
 *
 * <p>信号必须在持有事实的同一事务内发送，由 NotificationBus 在提交后投递。通知只是失效提示，权威事实仍由 {@code canvas_document.revision}
 * 回读。Function Run 的唤醒由共享的 durable work 通道负责。
 *
 * <p>通道名只由 {@link CanvasVersionNotifications#CHANNEL} 定义：写侧与监听侧引用同一常量，不保留第二处通道字符串。
 */
@Component
public class PostgresqlCanvasChangeNotifier {

  private final NotificationBus notifications;

  public PostgresqlCanvasChangeNotifier(NotificationBus notifications) {
    this.notifications = Objects.requireNonNull(notifications, "notifications");
  }

  /** 发布 revision 失效提示；调用方必须已确认 document 被插入或 revision 真实前进。 */
  public void revisionChanged(UUID canvasId, long revision) {
    Objects.requireNonNull(canvasId, "canvasId");
    requireTransaction();
    notifications.publish(CanvasVersionNotifications.CHANNEL, canvasId + ":" + revision);
  }

  static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Canvas change notification requires an active transaction");
    }
  }
}
