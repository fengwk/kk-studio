package fun.fengwk.kkstudio.harness.runtime;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/**
 * Command 关联回合身份的唯一读取入口。
 *
 * <p>未应用的命令读取 payload；已应用的命令 payload 已清空，权威来源是 {@code appliedEntryId} 指向的 TURN_START 的 identity。
 */
final class CommandTurns {

  private CommandTurns() {}

  /** 返回命令关联的冻结回合身份；缺少身份时返回 null，由调用方按其语义拒绝。 */
  static @Nullable TurnIdentity identity(HarnessStore.Transaction tx, ThreadCommand command) {
    if (command.type() != ThreadCommandType.USER_MESSAGE) {
      return null;
    }
    if (command.appliedEntryId() == null) {
      return ((UserMessageCommandPayload) command.payload()).identity();
    }
    Entry applied = tx.entries().find(command.appliedEntryId()).orElseThrow();
    return ((TurnStartPayload) applied.payload()).identity();
  }
}
