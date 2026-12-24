package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;

/** 请求前缀中单条消息的结构摘要：角色与内容数量，不含正文。 */
public record RequestSummaryMessage(AgentMessageRole role, int contentCount) {

  public RequestSummaryMessage {
    Objects.requireNonNull(role, "role");
    if (contentCount < 0) {
      throw new IllegalArgumentException("contentCount must not be negative");
    }
  }
}
