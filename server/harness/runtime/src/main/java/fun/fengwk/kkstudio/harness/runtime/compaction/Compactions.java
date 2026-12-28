package fun.fengwk.kkstudio.harness.runtime.compaction;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 从 root-to-head EntryPath 派生父 Thread COMPACTION_START…COMPACTION_END 协调区间的完整事实；{@link
 * CompactionPayload} 保存摘要正文与可选的模型元数据，mode、trigger 和 cut 从 {@link CompactionStartPayload} 的 {@link
 * CompactionStart} 读取。成功完成（complete）需要 SUMMARY mode、COMPACTION summary payload 和 COMPLETED
 * COMPACTION_END。
 */
public final class Compactions {

  private Compactions() {}

  /**
   * 一次已关闭（start+end 均已看到）或仍在 open 的压缩协调区间事实；不是模型 Turn。
   *
   * <p>{@code end} 为 null 表示该区间尚未关闭；{@code result} 为 null 表示区间内没有 COMPACTION summary（例如 NATIVE
   * 模式或错误关闭）。
   */
  public record CompactionSpan(
      CompactionStartPayload start,
      CompactionPayload result,
      CompactionEndPayload end,
      int startIndex,
      int resultIndex,
      int endIndex) {

    public CompactionSpan {
      start = Objects.requireNonNull(start, "start");
      if (result != null && end == null) {
        throw new IllegalArgumentException("a compaction result requires a closed COMPACTION_END");
      }
      if ((end == null) != (endIndex < 0)) {
        throw new IllegalArgumentException(
            "endIndex must be non-negative iff COMPACTION_END is present");
      }
    }

    public boolean complete() {
      return start.compaction().mode() == CompactionMode.SUMMARY && result != null && completed();
    }

    public boolean completed() {
      return end != null && end.outcome() == TurnEndOutcome.COMPLETED;
    }

    public CompactionStart freezing() {
      return start.compaction();
    }
  }

  /** 当前开放、归属 {@code ownerId} 且等待 Join 的 USER_REQUEST SUMMARY 压缩；其它情况为空。 */
  public static Optional<CompactionStart> openUserRequest(
      Optional<Entry> openCompactionStart, UUID ownerId) {
    return openCompactionStart
        .map(Entry::payload)
        .filter(CompactionStartPayload.class::isInstance)
        .map(CompactionStartPayload.class::cast)
        .filter(start -> start.compaction().mode() == CompactionMode.SUMMARY)
        .filter(start -> ownerId.equals(start.ownerThreadId()))
        .map(CompactionStartPayload::compaction)
        .filter(
            start ->
                start.trigger() == CompactionTrigger.USER_REQUEST
                    && start.joinInvocationId() != null);
  }

  /** 扫描 path，返回按路径顺序排列的全部 COMPACTION_START…COMPACTION_END 协调区间（含 open 区间）。 */
  public static List<CompactionSpan> scan(EntryPath path) {
    Objects.requireNonNull(path, "path");
    List<Entry> entries = path.entries();
    List<CompactionSpan> spans = new ArrayList<>();
    CompactionStartPayload open = null;
    int openIndex = -1;
    CompactionPayload openResult = null;
    int openResultIndex = -1;
    for (int i = 0; i < entries.size(); i++) {
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof CompactionStartPayload start) {
        open = start;
        openIndex = i;
        openResult = null;
        openResultIndex = -1;
        continue;
      }
      if (payload instanceof CompactionEndPayload end) {
        if (open != null) {
          spans.add(new CompactionSpan(open, openResult, end, openIndex, openResultIndex, i));
        }
        open = null;
        openIndex = -1;
        openResult = null;
        openResultIndex = -1;
        continue;
      }
      if (payload instanceof CompactionPayload result && open != null) {
        openResult = result;
        openResultIndex = i;
      }
    }
    if (open != null) {
      spans.add(new CompactionSpan(open, openResult, null, openIndex, openResultIndex, -1));
    }
    return List.copyOf(spans);
  }

  /** 路径上最近一次 complete 摘要压缩（没有则 empty）。 */
  public static Optional<CompactionSpan> latestComplete(EntryPath path) {
    List<CompactionSpan> spans = scan(path);
    for (int i = spans.size() - 1; i >= 0; i--) {
      if (spans.get(i).complete()) {
        return Optional.of(spans.get(i));
      }
    }
    return Optional.empty();
  }
}
