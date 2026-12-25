package fun.fengwk.kkstudio.platform.harness.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource.Event;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * HarnessChangeNotifications：各 harness channel 的协议只在此定义一次，且各自的通知只投递给自己的订阅源。
 *
 * <p>本测试固定绑定对应的 channel 与投递方向，防止组合根重新复制 channel 字符串或串线。
 */
class HarnessChangeNotificationsTest {

  private static final UUID THREAD = new UUID(0L, 7L);

  private HarnessChangeNotifications notifications;

  @BeforeEach
  void setUp() {
    notifications = new HarnessChangeNotifications();
  }

  @Test
  void bindingsUseTheSingleChannelProtocol() {
    assertEquals(
        HarnessNotificationChannel.THREAD_SNAPSHOT,
        notifications.threadSnapshotsNotification().channel());
    assertEquals(
        HarnessNotificationChannel.THREAD_TREE,
        notifications.executionTreeNotification().channel());
    assertEquals(
        HarnessNotificationChannel.TOOL_INTERACTION,
        notifications.interactionsNotification().channel());
  }

  @Test
  void everyNotificationOnlyReachesItsOwnSource() {
    List<Event> snapshots = new ArrayList<>();
    List<Event> trees = new ArrayList<>();
    List<Event> interactions = new ArrayList<>();
    notifications.threadSnapshots().subscribe(THREAD, snapshots::add);
    notifications.executionTree().subscribe(THREAD, trees::add);
    notifications.interactions().subscribe(THREAD, interactions::add);

    notifications.threadSnapshotsNotification().onNotification().accept(THREAD.toString());
    notifications.executionTreeNotification().onNotification().accept(THREAD.toString());
    notifications.interactionsNotification().onNotification().accept(THREAD.toString());

    assertEquals(List.of(new Event.Changed(THREAD)), snapshots);
    assertEquals(List.of(new Event.Changed(THREAD)), trees);
    assertEquals(List.of(new Event.Changed(THREAD)), interactions);
  }

  @Test
  void resyncOfOneSourceDoesNotTouchTheOthers() {
    List<Event> snapshots = new ArrayList<>();
    List<Event> trees = new ArrayList<>();
    List<Event> interactions = new ArrayList<>();
    notifications.threadSnapshots().subscribe(THREAD, snapshots::add);
    notifications.executionTree().subscribe(THREAD, trees::add);
    notifications.interactions().subscribe(null, interactions::add);

    // 重连只要求所绑定的失效源回读，不影响其它通道。
    notifications.threadSnapshotsNotification().onResync().run();
    notifications.interactionsNotification().onResync().run();

    assertEquals(List.of(new Event.Resync()), snapshots);
    assertEquals(List.of(), trees);
    assertEquals(List.of(new Event.Resync()), interactions);
  }
}
