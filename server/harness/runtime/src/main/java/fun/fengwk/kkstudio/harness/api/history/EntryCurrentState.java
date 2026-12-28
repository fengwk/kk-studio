package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 当前分类所需的 Entry 事实，不携带历史消息、计数或持久化快照。
 *
 * <p>{@code openTurnStartEntry} 与 {@code openCompactionStartEntry} 互斥可空；压缩协调起点不是 Turn 起点。{@code
 * referencedTurnStartEntry} 仅在去掉尾部控制 Entry 后的 head 是 {@code TURN_END} 时存在，并且必须是该 {@code TURN_END}
 * 引用、位于当前祖先链上的 {@code TURN_START}。{@code referencedCompactionStartEntry} 对 {@code COMPACTION_END}
 * 采用同样规则，供归属核对。
 */
public record EntryCurrentState(
    Entry head,
    Entry headIgnoringTrailingControlEntries,
    Entry openTurnStartEntry,
    Entry referencedTurnStartEntry,
    Entry openCompactionStartEntry,
    Entry referencedCompactionStartEntry,
    BranchSettings baseSettings) {

  public EntryCurrentState {
    head = Objects.requireNonNull(head, "head");
    headIgnoringTrailingControlEntries =
        Objects.requireNonNull(
            headIgnoringTrailingControlEntries, "headIgnoringTrailingControlEntries");
    baseSettings = Objects.requireNonNull(baseSettings, "baseSettings");
    if (openTurnStartEntry != null && openCompactionStartEntry != null) {
      throw new IllegalArgumentException(
          "a path cannot have both an open turn and open compaction");
    }
  }

  /** 当前尚未关闭的 {@code TURN_START}；没有 open Turn 时为空。 */
  public Optional<Entry> openTurnStart() {
    return Optional.ofNullable(openTurnStartEntry);
  }

  /** 当前尚未被 COMPACTION_END 关闭的 COMPACTION_START（非 Turn）；没有时为空。 */
  public Optional<Entry> openCompactionStart() {
    return Optional.ofNullable(openCompactionStartEntry);
  }

  /** 尾部有效边界是续写回合或续写压缩，且该边界由此 Thread 创建；共享历史不能触发续写。 */
  public boolean continuationDue(UUID threadId) {
    return switch (headIgnoringTrailingControlEntries.payload()) {
      case TurnEndPayload end -> end.continueModel() && ownedBy(referencedTurnStartEntry, threadId);
      case CompactionEndPayload end -> end.continueModel()
          && ownedBy(referencedCompactionStartEntry, threadId);
      default -> false;
    };
  }

  private static boolean ownedBy(Entry start, UUID threadId) {
    return start != null
        && start.payload() instanceof HistoryStartPayload source
        && threadId.equals(source.ownerThreadId());
  }

  /** 按完整路径派生当前状态；语义与 {@link EntryPath} 的对应访问器一致。 */
  public static EntryCurrentState from(EntryPath path) {
    Objects.requireNonNull(path, "path");
    Entry headIgnoringControl = path.headIgnoringTrailingControlEntries();
    Entry referenced = null;
    Entry referencedCompaction = null;
    if (headIgnoringControl.payload() instanceof TurnEndPayload end) {
      referenced = referencedTurnStart(path, end);
    } else if (headIgnoringControl.payload() instanceof CompactionEndPayload end) {
      referencedCompaction =
          path.entries().stream()
              .filter(entry -> entry.id().equals(end.compactionStartEntryId()))
              .findFirst()
              .orElseThrow();
    }
    return new EntryCurrentState(
        path.head(),
        headIgnoringControl,
        path.openTurnStart().orElse(null),
        referenced,
        path.openCompactionStart().orElse(null),
        referencedCompaction,
        path.baseSettings());
  }

  private static Entry referencedTurnStart(EntryPath path, TurnEndPayload end) {
    for (Entry entry : path.entries()) {
      if (entry.id().equals(end.turnStartEntryId())
          && entry.payload() instanceof TurnStartPayload) {
        return entry;
      }
    }
    throw new IllegalArgumentException(
        "TURN_END " + end.turnStartEntryId() + " does not reference a TURN_START on the path");
  }
}
