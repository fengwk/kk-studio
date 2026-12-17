package fun.fengwk.kkstudio.platform.catalog.model;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;

import java.util.Objects;

/** 解析已由调用方确定模型的生效 Variant；模型组没有组级 Variant。 */
public final class ModelDefaultVariantResolver {

  private ModelDefaultVariantResolver() {}

  /**
   * 纯 variant 解析：空 override 使用 {@code defaultVariant}，非空 override 与 defaultVariant 都必须由 {@code
   * config} 声明。
   */
  public static String resolveConfiguredVariant(
      String modelName, String overrideVariant, ModelConfigDTO config) {
    Objects.requireNonNull(config, "config");
    String variant = trimToNull(overrideVariant);
    if (variant == null) {
      variant = config.getDefaultVariant();
    }
    if (variant == null || variant.isBlank()) {
      throw new IllegalStateException("model defaultVariant missing: " + modelName);
    }
    String effectiveVariant = variant.trim();
    boolean declared =
        config.getVariants().stream()
            .anyMatch(candidate -> effectiveVariant.equals(candidate.getId()));
    if (!declared) {
      throw new IllegalArgumentException(
          "unknown agent model variant: model=" + modelName + ", variant=" + effectiveVariant);
    }
    return effectiveVariant;
  }

  private static String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
