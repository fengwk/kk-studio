package fun.fengwk.kkstudio.harness.api.entry;

/**
 * 实际执行模型的稳定目录引用与可选单模型 Variant。
 *
 * <p>{@code modelRef} 是目录资产的稳定引用（Builtin 为模型资产 UUID 的 canonical 字符串），不是展示名或上游 wire model；用于
 * AssistantMessageMetadata、MODEL_ATTEMPT_FAILURE 与 Builtin 执行事实。BranchSettings 经 ExecutionSelection
 * 携带 Driver 私有设置。
 */
public record ModelSelection(String modelRef, String variant) {

  public ModelSelection {
    modelRef = CanonicalNames.requireName(modelRef, "modelRef");
    if (variant != null) {
      variant = CanonicalNames.requireName(variant, "variant");
    }
  }

  /** 纯单模型选择便利构造：显式 variant。 */
  public static ModelSelection model(String modelRef, String variant) {
    return new ModelSelection(modelRef, variant);
  }
}
