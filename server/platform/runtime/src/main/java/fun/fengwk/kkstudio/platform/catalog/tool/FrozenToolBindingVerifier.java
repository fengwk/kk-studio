package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolRequirements;

import java.util.Objects;

/** 冻结 binding 与当前运行时目录的一致性校验：工具不存在，或完整定义、环境需求任一变化都拒绝，绝不按新定义执行旧参数。 */
public final class FrozenToolBindingVerifier {

  private FrozenToolBindingVerifier() {}

  /**
   * 按工具名在当前目录取回工具并核对冻结定义与环境需求。
   *
   * @throws ToolBindingMismatchException 工具不存在，或冻结定义、环境需求与当前目录不一致时
   */
  public static ToolContribution require(HarnessCatalog catalog, ToolBinding binding) {
    Objects.requireNonNull(catalog, "catalog");
    Objects.requireNonNull(binding, "binding");
    String toolName = binding.descriptor().name();
    ToolContribution contribution = catalog.findTool(toolName).orElse(null);
    if (contribution == null || binding.externalSource() != null) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.NOT_FOUND,
          "Frozen tool definition " + toolName + " is not registered");
    }
    if (!contribution.definition().equals(binding.definition())) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.MISMATCH,
          "Frozen tool definition " + toolName + " does not match its catalog definition");
    }
    ToolRequirements requirements = contribution.tool().requirements();
    if (binding.environmentSupport() != requirements.environmentSupport()) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.MISMATCH,
          "Frozen tool environment requirement does not match catalog requirements: " + toolName);
    }
    return contribution;
  }
}
