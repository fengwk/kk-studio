package fun.fengwk.kkstudio.harness.api.command;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.JsonObjects;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;
import java.util.UUID;

/**
 * 携带一条标准 USER AgentMessage 的 typed USER_MESSAGE payload。
 *
 * <p>{@code settings} 只在显式 start 输入上给出本轮新的分支设置；{@code preparationJson} 是 Driver 解释的准入准备结果 canonical
 * JSON object，不参与请求指纹。
 */
public record UserMessageCommandPayload(
    AgentMessage message,
    TurnIdentity identity,
    UUID appendToTurnId,
    @Nullable BranchSettings settings,
    @Nullable String preparationJson)
    implements ThreadCommandPayload {

  /** 准入准备结果的字符上限（bounded）。 */
  public static final int MAX_PREPARATION_JSON_CHARS = 4 * 1024 * 1024;

  public UserMessageCommandPayload(AgentMessage message) {
    this(message, null, null, null, null);
  }

  public UserMessageCommandPayload {
    message = Objects.requireNonNull(message, "message");
    if (appendToTurnId != null && identity == null) {
      throw new IllegalArgumentException("append requires a frozen execution identity");
    }
    if (appendToTurnId != null && !appendToTurnId.equals(identity.turnId())) {
      throw new IllegalArgumentException("appendToTurnId must equal the identity turnId");
    }
    if (message.role() != AgentMessageRole.USER) {
      throw new IllegalArgumentException("USER_MESSAGE requires a USER AgentMessage");
    }
    if (preparationJson != null) {
      JsonObjects.requireCanonicalObjectJson(
          preparationJson, "preparationJson", MAX_PREPARATION_JSON_CHARS);
    }
  }

  @Override
  public ThreadCommandType type() {
    return ThreadCommandType.USER_MESSAGE;
  }
}
