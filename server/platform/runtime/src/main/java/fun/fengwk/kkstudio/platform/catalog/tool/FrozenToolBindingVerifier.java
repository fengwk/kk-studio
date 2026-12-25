package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;

import java.util.Objects;

/** 冻结 binding 与当前运行时目录的一致性校验：工具不存在，或完整定义、环境需求任一变化都拒绝，绝不按新定义执行旧参数。 */
public final class FrozenToolBindingVerifier {

  private FrozenToolBindingVerifier() {}

  /**
   * 在给定冻结目录上取回 binding 声明的贡献。
   *
   * @throws ToolBindingMismatchException 任一冻结事实与 binding 不一致时
   */
  public static ToolContribution require(HarnessCatalog catalog, ToolBinding binding) {
    Objects.requireNonNull(catalog, "catalog");
    Objects.requireNonNull(binding, "binding");
    String toolName = binding.descriptor().name();
    ToolContribution contribution = catalog.findTool(toolName).orElse(null);
    if (contribution == null) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.NOT_FOUND,
          "Frozen tool definition " + toolName + " is not registered");
    }
    if (!contribution.definition().equals(binding.definition())) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.DEFINITION,
          "Frozen tool definition " + toolName + " does not match its catalog definition");
    }
    ToolRequirements requirements = contribution.tool().requirements();
    if (binding.environmentSupport() != requirements.environmentSupport()) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.REQUIREMENTS,
          "Frozen tool environment requirement does not match catalog requirements: " + toolName);
    }
    return contribution;
  }
}
