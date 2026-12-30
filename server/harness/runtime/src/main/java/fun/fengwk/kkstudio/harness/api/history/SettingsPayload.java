package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;

import java.util.Objects;

/**
 * 压缩分支创建时 append 的 branch settings 快照。
 *
 * <p>它记录分支起始的 {@link BranchSettings} 完整快照，是 append-only 的 branch 事实：不打开 / 关闭
 * Turn、不调度模型、不产生任何消息。{@link EntryPath#baseSettings()} 与跳过尾部控制 Entry 的 classifier / materializer
 * 都必须把它视为最新生效快照；它绝不是人工空 turn，也不改写旧 TURN_START。
 *
 * <p>{@code ownerThreadId} 记录该快照所属的 Thread。
 */
public record SettingsPayload(BranchSettings settings, Long ownerThreadId) implements EntryPayload {

  public SettingsPayload {
    if (ownerThreadId != null && ownerThreadId <= 0) {
      throw new IllegalArgumentException("ownerThreadId must be positive");
    }
    settings = Objects.requireNonNull(settings, "settings");
    ownerThreadId = Objects.requireNonNull(ownerThreadId, "ownerThreadId");
  }

  @Override
  public EntryType type() {
    return EntryType.SETTINGS;
  }
}
