package fun.fengwk.kkstudio.platform.harness.notification;

import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;

/**
 * Harness 提示型失效的平台入口：集中 Thread 快照、执行树与待处理交互 LISTEN channel 的协议与进程内分发。
 *
 * <p>三个源都是提示型 {@link NotificationInvalidationHub}。本类不创建连接或线程；统一 LISTEN 循环由组合根持有，只按 {@link
 * HarnessNotificationBinding} 投递 payload 与重连 resync。
 */
public final class HarnessChangeNotifications {

  private final NotificationInvalidationHub threadSnapshots = new NotificationInvalidationHub();
  private final NotificationInvalidationHub executionTree = new NotificationInvalidationHub();
  private final NotificationInvalidationHub interactions = new NotificationInvalidationHub();

  public NotificationInvalidationSource threadSnapshots() {
    return threadSnapshots;
  }

  public NotificationInvalidationSource executionTree() {
    return executionTree;
  }

  public NotificationInvalidationSource interactions() {
    return interactions;
  }

  /** Thread 快照失效通知绑定。 */
  public HarnessNotificationBinding threadSnapshotsNotification() {
    return new HarnessNotificationBinding(
        HarnessNotificationChannel.THREAD_SNAPSHOT,
        threadSnapshots::onNotification,
        threadSnapshots::broadcastResync);
  }

  /** 执行树失效通知绑定。 */
  public HarnessNotificationBinding executionTreeNotification() {
    return new HarnessNotificationBinding(
        HarnessNotificationChannel.THREAD_TREE,
        executionTree::onNotification,
        executionTree::broadcastResync);
  }

  /** 待处理交互失效通知绑定。 */
  public HarnessNotificationBinding interactionsNotification() {
    return new HarnessNotificationBinding(
        HarnessNotificationChannel.TOOL_INTERACTION,
        interactions::onNotification,
        interactions::broadcastResync);
  }
}
