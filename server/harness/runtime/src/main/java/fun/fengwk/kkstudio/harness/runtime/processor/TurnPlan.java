package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次 turn 的不可变内存计划：在同一 store transaction 内锁 Thread、读取 queued Command 快照与 cutoff、校验 claim
 * 后构造，随即在同一事务内交给 {@link AgentDriver} 并提交。它不写任何 durable 状态，也不存在事务外解析或第二次 CAS。
 *
 * <p>{@code candidatePath} 是 source path + candidate Entries 的完整合法 root-to-head 链（candidate Entry
 * 已分配稳定 ID 但尚未持久化），交给 {@link AgentDriver} 使用；解析完成后 直接在当前事务内原子提交。Thread YOLO 取自同一事务已锁定的当前值，不进入 plan。
 *
 * <p>{@code cutoffSequence} 是本次 INPUT 冻结的已接受序列上界（{@code nextCommandSequence - 1}）； {@code
 * appliedEntryIds} 给出每条已消费 Command 的物化坐标：用户输入引用 TURN_START，系统通知引用自身 NOTIFICATION Entry。
 * 提交时同一事务把该坐标写入 Command、推进 head、输入水位与 Invocation。
 */
record TurnPlan(
    UUID threadId,
    UUID sessionId,
    long cutoffSequence,
    List<ThreadCommand> plannedCommands,
    List<ThreadCommand> consumedCommands,
    Map<Long, UUID> appliedEntryIds,
    List<Entry> candidateEntries,
    EntryPath candidatePath,
    UUID turnStartEntryId,
    UUID candidateHeadEntryId,
    TurnStartReason reason,
    String preparationJson) {

  TurnPlan {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(sessionId, "sessionId");
    if (cutoffSequence < 0) {
      throw new IllegalArgumentException("cutoffSequence must not be negative");
    }
    plannedCommands = List.copyOf(plannedCommands);
    consumedCommands = List.copyOf(consumedCommands);
    appliedEntryIds = Map.copyOf(appliedEntryIds);
    candidateEntries = List.copyOf(candidateEntries);
    candidatePath = Objects.requireNonNull(candidatePath, "candidatePath");
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    Objects.requireNonNull(candidateHeadEntryId, "candidateHeadEntryId");
    reason = Objects.requireNonNull(reason, "reason");
  }

  /** 接续已落库的失败压缩区间，保留候选 ID、原命令快照及消费位置。 */
  TurnPlan afterFailedCompaction(EntryPath sourcePath) {
    List<Entry> candidates = new ArrayList<>(candidateEntries);
    Entry first = candidates.getFirst();
    candidates.set(
        0,
        new Entry(
            first.id(),
            first.sessionId(),
            sourcePath.head().id(),
            first.payload(),
            first.createdAt()));
    List<Entry> entries = new ArrayList<>(sourcePath.entries());
    entries.addAll(candidates);
    return new TurnPlan(
        threadId,
        sessionId,
        cutoffSequence,
        plannedCommands,
        consumedCommands,
        appliedEntryIds,
        candidates,
        new EntryPath(entries),
        turnStartEntryId,
        candidateHeadEntryId,
        reason,
        preparationJson);
  }

  /** 取该 sequence 已消费 Command 的物化坐标；未被消费返回 null。 */
  UUID appliedEntryId(long sequence) {
    return appliedEntryIds.get(sequence);
  }

  /** continuation/compaction 未消费的真实输入命令（user-like 或通知）仍 queued 时需要一次显式 THREAD wake。 */
  boolean hasDeferredUserMessages() {
    for (ThreadCommand command : plannedCommands) {
      if ((command.type().isMessage() || command.type().isNotification())
          && !consumedCommands.contains(command)) {
        return true;
      }
    }
    return false;
  }
}
