package fun.fengwk.kkstudio.harness.runtime.compaction;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 从 root-to-head EntryPath 派生每个 COMPACTION turn 的完整事实；{@link CompactionPayload}
 * 保存摘要正文与可选的模型元数据，mode、trigger 和 cut 从 enclosing TURN_START 的 {@link CompactionStart}
 * 读取。成功完成（complete）需要 SUMMARY mode、COMPACTION summary payload 和 COMPLETED TURN_END。
 */
public final class CompactionTurns {

  private CompactionTurns() {}

  /** Planner 和 Fork 只以闭合回合为边界，按 TURN_END 的引用定位完整回合。 */
  public static int closedTurnStartIndex(List<Entry> entries, int endIndex) {
    TurnEndPayload end = (TurnEndPayload) entries.get(endIndex).payload();
    for (int i = endIndex - 1; i > 0; i--) {
      Entry entry = entries.get(i);
      if (entry.payload() instanceof TurnStartPayload
          && entry.id().equals(end.turnStartEntryId())) {
        return i;
      }
    }
    throw new IllegalStateException("missing turn start for compaction boundary");
  }

  /**
   * 一次已完全关闭（start+end 均已看到）或仍在 open 的 COMPACTION turn 的不可变事实。
   *
   * <p>{@code end} 为 null 表示该压缩 turn 尚未关闭；{@code result} 为 null 表示 turn 内没有 COMPACTION payload（例如
   * NATIVE 模式压缩以 NativeCompactionPayload 结束，或错误 / 停止 barrier 结束）。
   */
  public record CompactionTurn(
      TurnStartPayload start,
      CompactionPayload result,
      TurnEndPayload end,
      int startIndex,
      int resultIndex,
      int endIndex) {

    public CompactionTurn {
      start = Objects.requireNonNull(start, "start");
      if (start.reason() != TurnStartReason.COMPACTION) {
        throw new IllegalArgumentException("compaction turn facts require a COMPACTION TURN_START");
      }
      if (result != null && end == null) {
        throw new IllegalArgumentException(
            "a completed compaction result requires its enclosing TURN_END");
      }
      if ((end == null) != (endIndex < 0)) {
        throw new IllegalArgumentException("endIndex must be non-negative iff TURN_END is present");
      }
    }

    public boolean complete() {
      return start.compaction().mode() == CompactionMode.SUMMARY && result != null && completed();
    }

    /** 是否已有 outcome 为 COMPLETED 的 TURN_END（不要求 compression result）。 */
    public boolean completed() {
      return end != null && end.outcome() == TurnEndOutcome.COMPLETED;
    }

    public CompactionStart freezing() {
      return start.compaction();
    }
  }

  /**
   * 当前开放、归属 {@code ownerId} 且正在等待 Join（{@code joinInvocationId} 非空）的 USER_REQUEST COMPACTION 回合的
   * {@link CompactionStart}；其它回合为空。
   */
  public static Optional<CompactionStart> openUserRequest(Optional<Entry> openTurn, UUID ownerId) {
    return openTurn
        .map(entry -> (TurnStartPayload) entry.payload())
        .filter(start -> start.reason() == TurnStartReason.COMPACTION)
        .filter(start -> ownerId.equals(start.ownerThreadId()))
        .map(TurnStartPayload::compaction)
        .filter(
            start ->
                start.trigger() == CompactionTrigger.USER_REQUEST
                    && start.joinInvocationId() != null);
  }

  /** 扫描 path，返回按路径顺序排列的全部 COMPACTION turn 事实（open 且无 result/end 的也返回）。 */
  public static List<CompactionTurn> scan(EntryPath path) {
    Objects.requireNonNull(path, "path");
    List<Entry> entries = path.entries();
    List<CompactionTurn> turns = new ArrayList<>();
    TurnStartPayload open = null;
    int openIndex = -1;
    CompactionPayload openResult = null;
    int openResultIndex = -1;
    for (int i = 0; i < entries.size(); i++) {
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof TurnStartPayload start) {
        open = start.reason() == TurnStartReason.COMPACTION ? start : null;
        openIndex = start.reason() == TurnStartReason.COMPACTION ? i : -1;
        openResult = null;
        openResultIndex = -1;
        continue;
      }
      if (payload instanceof TurnEndPayload end) {
        if (open != null) {
          turns.add(new CompactionTurn(open, openResult, end, openIndex, openResultIndex, i));
        }
        open = null;
        openIndex = -1;
        openResult = null;
        openResultIndex = -1;
        continue;
      }
      if (payload instanceof CompactionPayload result) {
        if (open == null) {
          throw new IllegalStateException(
              "COMPACTION payload at index " + i + " has no enclosing COMPACTION TURN_START");
        }
        openResult = result;
        openResultIndex = i;
      }
    }
    if (open != null) {
      turns.add(new CompactionTurn(open, openResult, null, openIndex, openResultIndex, -1));
    }
    return List.copyOf(turns);
  }

  /** 路径上最近一次 complete 压缩（没有则 empty）。 */
  public static Optional<CompactionTurn> latestComplete(EntryPath path) {
    List<CompactionTurn> turns = scan(path);
    for (int i = turns.size() - 1; i >= 0; i--) {
      if (turns.get(i).complete()) {
        return Optional.of(turns.get(i));
      }
    }
    return Optional.empty();
  }
}
