package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次原生普通输入启动的不可变事实：它不是模型回合，引用控制身份、分支设置、归属 Thread 与本次输入。
 *
 * <p>在收到真实原生模型步骤证据前作为启动、授权、控制、退出与回执锚点；后续模型 TURN_START 另行写入。
 */
public record NativeLaunchPayload(
    TurnIdentity identity, BranchSettings settings, UUID ownerThreadId, List<AgentMessage> input)
    implements EntryPayload, IdentityPayload {

  public NativeLaunchPayload {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(ownerThreadId, "ownerThreadId");
    Objects.requireNonNull(input, "input");
    input = List.copyOf(input);
    if (input.isEmpty()
        || input.stream()
            .anyMatch(message -> message == null || message.role() != AgentMessageRole.USER)) {
      throw new IllegalArgumentException("native launch requires USER input messages");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.NATIVE_LAUNCH;
  }
}
