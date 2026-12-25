package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Optional;
import java.util.UUID;

/** 按原调用 ID 查找已写入历史的工具结果：只认目标 Thread 当前路径上、由该 Thread 自己的回合产生的结果。 */
final class MaterializedToolResults {

  private MaterializedToolResults() {}

  static Optional<MessagePayload> find(
      HarnessStore.Transaction tx, ThreadState thread, UUID invocationId) {
    Entry found =
        tx.entries().findToolResultByInvocationId(thread.sessionId(), invocationId).orElse(null);
    if (found == null) {
      return Optional.empty();
    }
    UUID turnOwner = null;
    for (Entry entry : tx.entries().loadPath(thread.headEntryId()).entries()) {
      if (entry.payload() instanceof TurnStartPayload start) {
        turnOwner = start.ownerThreadId();
      }
      if (entry.id().equals(found.id())) {
        return thread.id().equals(turnOwner)
            ? Optional.of((MessagePayload) entry.payload())
            : Optional.empty();
      }
    }
    return Optional.empty();
  }
}
