package fun.fengwk.kkstudio.harness.runtime.thread;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;

/**
 * 本 Thread 自身输入需求的统一判据：QUEUED 的消息/系统通知，或已物化但尚未被 INPUT 接纳（sequence 超过 {@code inputThroughSequence}）的
 * APPLIED 系统通知。
 *
 * <p>Processor 的 turn 规划与终止边界的 Join 结算必须使用同一规则，避免两个入口对「本 Thread 是否仍有待处理输入」产生分歧。判据只按本 Thread 自己的
 * Command 判定，绝不从共享/继承历史推断。
 */
public final class ThreadInputDemand {

  private ThreadInputDemand() {}

  /** 本 Thread 是否存在需要驱动的输入需求。 */
  public static boolean hasInputDemand(HarnessStore.Transaction tx, ThreadState thread) {
    return hasInputDemand(tx, thread, tx.commands().listQueued(thread.id()));
  }

  static boolean hasInputDemand(
      HarnessStore.Transaction tx, ThreadState thread, List<ThreadCommand> queued) {
    if (hasQueuedDemand(queued, thread.kind())) {
      return true;
    }
    return hasUnconsumedNotification(tx, thread);
  }

  /** queued 快照中是否存在需要驱动 turn 的输入（USER_MESSAGE、USER CUSTOM_MESSAGE 或唤醒本 Thread 的系统 NOTIFICATION）。 */
  public static boolean hasQueuedDemand(List<ThreadCommand> queued, ThreadKind recipientKind) {
    for (ThreadCommand command : queued) {
      if (command.type().isMessage()
          || (command.payload() instanceof NotificationCommandPayload notification
              && notification.notification().wakesModel(recipientKind))) {
        return true;
      }
    }
    return false;
  }

  /** 已物化但位于输入水位之后的 APPLIED 系统通知是否仍待 INPUT 接纳。 */
  public static boolean hasUnconsumedNotification(HarnessStore.Transaction tx, ThreadState thread) {
    return tx.commands().hasAppliedNotificationAfter(thread.id(), thread.inputThroughSequence());
  }
}
