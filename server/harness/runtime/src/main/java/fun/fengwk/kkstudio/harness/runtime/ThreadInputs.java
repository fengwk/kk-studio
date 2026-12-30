package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 单条输入的事务内写入。 */
final class ThreadInputs {

  private ThreadInputs() {}

  /** 把一条已通过准入的输入写入已锁定的 Thread。命令、下一序号、可运行状态和 THREAD Work 在同一事务内推进。 */
  static ThreadCommand accept(
      HarnessStore.Transaction tx,
      ThreadState thread,
      ThreadCommandPayload payload,
      CommandKeyKind keyKind,
      UUID idempotencyKey,
      String requestHash,
      Long submittedBy,
      boolean clearYolo,
      Instant now) {
    ThreadCommand command =
        new ThreadCommand(
            thread.id(),
            thread.nextCommandSequence(),
            payload,
            idempotencyKey,
            requestHash,
            null,
            null,
            null,
            now,
            submittedBy,
            keyKind);
    tx.commands().insert(List.of(command));
    tx.threads().update(thread.acceptInput(clearYolo, now));
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    return command;
  }
}
