package fun.fengwk.kkstudio.harness.api.entry;

/**
 * 实际执行模型的稳定目录引用与可选单模型 Variant。
 *
 * <p>{@code modelRef} 是目录资产的稳定引用，不是展示名或上游 wire model；用于
 * AssistantMessageMetadata、MODEL_ATTEMPT_FAILURE 与 Builtin 执行事实。BranchSettings 经 ExecutionSelection
 * 携带 Driver 私有设置。
 */
public record ModelSelection(Long modelRef, String variant) {

  public ModelSelection {
    if (modelRef == null || modelRef <= 0) {
      throw new IllegalArgumentException("modelRef must be positive");
    }
    if (variant != null) {
      variant = CanonicalNames.requireName(variant, "variant");
    }
  }

  /** 纯单模型选择便利构造：显式 variant。 */
  public static ModelSelection model(Long modelRef, String variant) {
    return new ModelSelection(modelRef, variant);
  }
}
