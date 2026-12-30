package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.List;
import java.util.Objects;

/**
 * 一次原生普通输入启动的不可变事实：它不是模型回合，引用分支设置、归属 Thread 与本次输入，并可在执行路径锚定控制身份。
 *
 * <p>{@code input} 可为空：只由任务通知触发的准入没有用户正文。
 *
 * <p>{@code identity} 仅在共享/Fork 复制后的历史快照中为空；执行路径写入必须使用 {@link #execution} 保证非空。 持久化时 {@code
 * identity} 只保存控制授权数字 ID 引用字符串。
 */
public record NativeLaunchPayload(
    @Nullable TurnIdentity identity,
    BranchSettings settings,
    Long ownerThreadId,
    List<AgentMessage> input)
    implements EntryPayload, HistoryStartPayload {

  public static NativeLaunchPayload execution(
      TurnIdentity identity,
      BranchSettings settings,
      Long ownerThreadId,
      List<AgentMessage> input) {
    return new NativeLaunchPayload(
        Objects.requireNonNull(identity, "identity"), settings, ownerThreadId, input);
  }

  public NativeLaunchPayload {
    if (ownerThreadId != null && ownerThreadId <= 0) {
      throw new IllegalArgumentException("ownerThreadId must be positive");
    }
    Objects.requireNonNull(settings, "settings");
    if (identity != null && !settings.agentId().equals(identity.agent().agentId())) {
      throw new IllegalArgumentException("settings agent must match the turn identity agent");
    }
    Objects.requireNonNull(ownerThreadId, "ownerThreadId");
    Objects.requireNonNull(input, "input");
    input = List.copyOf(input);
    if (input.stream()
        .anyMatch(message -> message == null || message.role() != AgentMessageRole.USER)) {
      throw new IllegalArgumentException("native launch input must be USER messages");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.NATIVE_LAUNCH;
  }
}
