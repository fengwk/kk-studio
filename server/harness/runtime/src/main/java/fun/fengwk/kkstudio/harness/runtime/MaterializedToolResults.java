package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 已物化工具结果的只读查找：按原调用 ID 找到结果 Entry，要求它位于目标 Thread 当前 head 路径上， 且其之前最近的 TURN_START 由该 Thread 发起。 */
final class MaterializedToolResults {

  private MaterializedToolResults() {}

  static Optional<MessagePayload> find(
      HarnessStore.Transaction tx, ThreadState thread, UUID invocationId) {
    Entry found =
        tx.entries().findToolResultByInvocationId(thread.sessionId(), invocationId).orElse(null);
    if (found == null) {
      return Optional.empty();
    }
    EntryPath headPath = tx.entries().loadPath(thread.headEntryId());
    List<Entry> path = headPath.entries();
    int resultIndex = -1;
    for (int i = 0; i < path.size(); i++) {
      if (path.get(i).id().equals(found.id())) {
        resultIndex = i;
        break;
      }
    }
    if (resultIndex < 0) {
      return Optional.empty();
    }
    for (int i = resultIndex - 1; i >= 0; i--) {
      if (path.get(i).payload() instanceof TurnStartPayload start) {
        return start.ownerThreadId().equals(thread.id())
            ? Optional.of((MessagePayload) path.get(resultIndex).payload())
            : Optional.empty();
      }
    }
    return Optional.empty();
  }
}
