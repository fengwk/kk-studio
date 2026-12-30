package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;

import java.util.Objects;

/**
 * 一次 response turn 开始处的不可变 durable 边界。
 *
 * <p>{@code ownerThreadId} 始终记录创建该 turn 的 Thread。{@code settings} 始终是 Thread 自己的分支设置，后续 turn 由它继承。
 *
 * <p>{@code identity} 只保存执行身份引用；Agent 配置、提示词、工具与模型在每次模型调用时按引用读取。
 */
public record TurnStartPayload(
    TurnStartReason reason, BranchSettings settings, Long ownerThreadId, TurnIdentity identity)
    implements EntryPayload, HistoryStartPayload {

  public TurnStartPayload(TurnStartReason reason, BranchSettings settings, Long ownerThreadId) {
    this(reason, settings, ownerThreadId, null);
  }

  /** Constructs a newly executable turn; unlike history constructors, identity is mandatory. */
  public static TurnStartPayload execution(
      TurnStartReason reason, BranchSettings settings, Long ownerThreadId, TurnIdentity identity) {
    return new TurnStartPayload(
        reason, settings, ownerThreadId, Objects.requireNonNull(identity, "identity"));
  }

  public TurnStartPayload {
    if (ownerThreadId != null && ownerThreadId <= 0) {
      throw new IllegalArgumentException("ownerThreadId must be positive");
    }
    reason = Objects.requireNonNull(reason, "reason");
    settings = Objects.requireNonNull(settings, "settings");
    ownerThreadId = Objects.requireNonNull(ownerThreadId, "ownerThreadId");
    if (identity != null && !settings.agentId().equals(identity.agent().agentId())) {
      throw new IllegalArgumentException("settings agent must match the turn identity agent");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.TURN_START;
  }
}
