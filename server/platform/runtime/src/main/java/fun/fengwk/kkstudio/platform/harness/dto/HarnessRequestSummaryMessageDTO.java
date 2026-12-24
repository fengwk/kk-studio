package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;

import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

/** 请求前缀中单条消息的结构摘要：角色与内容数量，不含正文。 */
@Data
public class HarnessRequestSummaryMessageDTO {

  /** 消息角色。 */
  private AgentMessageRole role;

  /** 消息内容项数量。 */
  private int contentCount;
}
