package fun.fengwk.kkstudio.harness.runtime.history;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 原生启动/终止事实进入模型上下文与公开正文的唯一纯取值规则（无 Store、无时钟、无副作用）。
 *
 * <p>{@code NATIVE_LAUNCH.input} 仅在该 launch 之后、下一个 NATIVE_LAUNCH/NATIVE_TERMINAL 之前没有 TURN_START 时才算未进入模型回合的输入；
 * 已有 TURN_START 时其 USER Message 已是正文，绝不重复。{@code NATIVE_TERMINAL.unansweredInput} 始终算正文，位置在 terminal Entry 处。
 * 其它 payload 返回空列表，调用方可与自身既有的 MESSAGE/CUSTOM_MESSAGE/NOTIFICATION 分支并列使用而不重复。
 */
public final class HistoryBodyMessages {
  private HistoryBodyMessages() {}

  public static List<AgentMessage> bodyMessages(List<Entry> entries, int index) {
    Objects.requireNonNull(entries, "entries");
    var payload = entries.get(index).payload();
    if (payload instanceof NativeLaunchPayload launch) {
      return hasModelTurnBeforeNextBoundary(entries, index) ? List.of() : launch.input();
    }
    if (payload instanceof NativeTerminalPayload terminal) {
      return terminal.unansweredInput();
    }
    return List.of();
  }

  /** 公开/交接/导出正文使用的脱敏消息版本，规则与 {@link #bodyMessages(List, int)} 完全一致。 */
  public static List<AgentMessage> sharedBodyMessages(List<Entry> entries, int index) {
    return bodyMessages(entries, index).stream()
        .map(VisibleHistory::sharedMessage)
        .toList();
  }

  public static List<AgentMessage> bodyMessages(List<Entry> entries) {
    Objects.requireNonNull(entries, "entries");
    List<AgentMessage> result = new ArrayList<>();
    for (int i = 0; i < entries.size(); i++) {
      result.addAll(bodyMessages(entries, i));
    }
    return List.copyOf(result);
  }

  private static boolean hasModelTurnBeforeNextBoundary(List<Entry> entries, int launchIndex) {
    for (int i = launchIndex + 1; i < entries.size(); i++) {
      var payload = entries.get(i).payload();
      if (payload instanceof NativeLaunchPayload || payload instanceof NativeTerminalPayload) {
        return false;
      }
      if (payload instanceof TurnStartPayload) {
        return true;
      }
    }
    return false;
  }
}
