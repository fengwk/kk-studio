package fun.fengwk.kkstudio.harness.tool;

import java.util.Objects;

/** 工具执行完成后返回的模型可见结果。 */
public record ToolOutcome(ToolResult result) {
  public ToolOutcome {
    Objects.requireNonNull(result, "result");
  }
}
