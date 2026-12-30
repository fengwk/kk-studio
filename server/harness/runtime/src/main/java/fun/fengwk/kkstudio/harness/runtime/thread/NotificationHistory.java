package fun.fengwk.kkstudio.harness.runtime.thread;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 将排队的系统通知直接追加到历史并标记已应用。 */
public final class NotificationHistory {

  private NotificationHistory() {}

  /**
   * 按给定顺序把通知命令追加为 NOTIFICATION Entry，并标记命令已应用到自身 Entry。
   *
   * @param commands 已按 sequence 升序的通知命令，不能为空
   * @return 追加后的 head；推进 Thread 由调用方负责
   */
  public static Long append(
      HarnessStore.Transaction tx,
      Long sessionId,
      Long head,
      List<ThreadCommand> commands,
      Instant now) {
    List<ThreadCommand> applied = new ArrayList<>(commands.size());
    for (ThreadCommand command : commands) {
      NotificationCommandPayload payload = (NotificationCommandPayload) command.payload();
      Long entryId = tx.nextId();
      tx.entries().insert(new Entry(entryId, sessionId, head, payload.notification(), now));
      applied.add(command.markApplied(entryId));
      head = entryId;
    }
    tx.commands().update(applied);
    return head;
  }
}
