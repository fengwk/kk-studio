package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;

import java.util.Objects;

/**
 * 父 Thread 一次压缩协调的起点（非 Turn 边界）：冻结摘要切分或原生压缩请求与执行身份。
 *
 * <p>SUMMARY 模式的真实摘要模型 Turn 只发生在子 COMPACTION Thread 中；本起点与对应的 {@link CompactionEndPayload}
 * 之间只保存协调结果事实（COMPACTION 摘要、NATIVE_COMPACTION 或 ASSISTANT_ERROR）。
 */
public record CompactionStartPayload(
    CompactionStart compaction, BranchSettings settings, Long ownerThreadId, TurnIdentity identity)
    implements EntryPayload, HistoryStartPayload {

  /** Constructs an executable coordination boundary; identity is mandatory. */
  public static CompactionStartPayload execution(
      CompactionStart compaction,
      BranchSettings settings,
      Long ownerThreadId,
      TurnIdentity identity) {
    return new CompactionStartPayload(
        compaction, settings, ownerThreadId, Objects.requireNonNull(identity, "identity"));
  }

  public CompactionStartPayload {
    if (ownerThreadId != null && ownerThreadId <= 0) {
      throw new IllegalArgumentException("ownerThreadId must be positive");
    }
    compaction = Objects.requireNonNull(compaction, "compaction");
    settings = Objects.requireNonNull(settings, "settings");
    ownerThreadId = Objects.requireNonNull(ownerThreadId, "ownerThreadId");
    if (identity != null && !settings.agentId().equals(identity.agent().agentId())) {
      throw new IllegalArgumentException("settings agent must match the compaction identity agent");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.COMPACTION_START;
  }
}
