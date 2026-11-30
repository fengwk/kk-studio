package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

/** 服务端解析的待办来源。 */
@Data
public class InteractionSourceDTO {

  /** {@code WORKSPACE} 或 {@code AGENT_TASK}。 */
  private String kind;

  /** Workspace ID 或独立执行根的 Thread ID。 */
  private String id;

  private @Nullable String title;

  /** 独立任务没有 Workspace 页面。 */
  private @Nullable String link;
}
