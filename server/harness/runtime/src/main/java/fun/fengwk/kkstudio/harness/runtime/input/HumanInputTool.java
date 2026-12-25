package fun.fengwk.kkstudio.harness.runtime.input;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;

/**
 * 运行时拥有的人工输入工具身份。
 *
 * <p>{@code ask_user} 是唯一可把 ToolInvocation 置为 WAITING_INPUT 的工具：它的“执行”就是等待人类作答，因此不接受
 * Environment、不进入权限审批、也不由模型自行生成 questionId / optionId。
 *
 * <p>工具名在目录内全局唯一，{@link ToolBinding} 由服务端在规划时冻结；只有工具名为 {@code ask_user} 的冻结调用才能进入 WAITING_INPUT。
 */
public final class HumanInputTool {

  private HumanInputTool() {}

  /**
   * 冻结 binding 是否是人工输入工具。
   *
   * @param binding 该调用冻结的 Tool binding
   * @return 工具名为 {@code ask_user} 时为 true
   */
  public static boolean isHumanInputTool(ToolBinding binding) {
    return BuiltinTools.ASK_USER.equals(binding.descriptor().name());
  }
}
