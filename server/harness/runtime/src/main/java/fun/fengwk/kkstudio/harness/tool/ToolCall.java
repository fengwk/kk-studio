package fun.fengwk.kkstudio.harness.tool;

import fun.fengwk.kkstudio.common.json.JsonValues;

/** 已完成的模型工具调用；构造时保留 canonical JSON，执行前由 {@link ToolArgumentCanonicalizer} 取得归一化后的不可变副本。 */
public record ToolCall(String id, String toolName, String argumentsJson) {

  public ToolCall {
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("id must not be blank");
    }
    if (toolName == null || toolName.isBlank()) {
      throw new IllegalArgumentException("toolName must not be blank");
    }
    argumentsJson = JsonValues.requireJsonObject(argumentsJson, "argumentsJson");
  }
}
