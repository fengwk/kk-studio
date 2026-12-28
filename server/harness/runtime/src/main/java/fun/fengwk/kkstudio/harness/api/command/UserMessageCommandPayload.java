package fun.fengwk.kkstudio.harness.api.command;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.JsonObjects;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;

/**
 * 携带一条标准 USER AgentMessage 的 typed USER_MESSAGE payload。
 *
 * <p>{@code settings} 只在显式 start 输入上给出本轮新的分支设置；{@code preparationJson} 是 Driver 解释的准入准备结果 canonical
 * JSON object，不参与请求指纹。
 */
public record UserMessageCommandPayload(
    AgentMessage message,
    TurnIdentity identity,
    @Nullable BranchSettings settings,
    @Nullable String preparationJson)
    implements ThreadCommandPayload {

  /** 准入准备结果的字符上限（bounded）。 */
  public static final int MAX_PREPARATION_JSON_CHARS = 4 * 1024 * 1024;

  public UserMessageCommandPayload(AgentMessage message) {
    this(message, null, null, null);
  }

  public UserMessageCommandPayload {
    message = Objects.requireNonNull(message, "message");
    if (identity != null && settings == null && preparationJson != null) {
      throw new IllegalArgumentException("appended input cannot change the frozen preparation");
    }
    if (message.role() != AgentMessageRole.USER) {
      throw new IllegalArgumentException("USER_MESSAGE requires a USER AgentMessage");
    }
    if (preparationJson != null) {
      JsonObjects.requireCanonicalObjectJson(
          preparationJson, "preparationJson", MAX_PREPARATION_JSON_CHARS);
    }
  }

  /** 已接纳的启动消息冻结分支设置；追加消息只引用当前控制目标，不改变设置。 */
  public boolean isAppend() {
    return identity != null && settings == null;
  }

  @Override
  public ThreadCommandType type() {
    return ThreadCommandType.USER_MESSAGE;
  }
}
