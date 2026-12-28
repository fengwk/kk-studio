package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelDefaultVariantResolver;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.BuiltinModelSpec;

/** 配置同步对 Builtin 模型引用与导入后 variant 的判定。 */
public final class BuiltinConfigSyncAdapter {

  private BuiltinConfigSyncAdapter() {}

  public static VariantIssue variantIssue(
      BuiltinModelSpec selection, ModelKind kind, ModelConfigDTO config) {
    if (selection.variant() == null) {
      return null;
    }
    if (kind == ModelKind.GROUP) {
      return VariantIssue.GROUP_VARIANT;
    }
    try {
      ModelDefaultVariantResolver.resolveConfiguredVariant(
          selection.modelName(), selection.variant(), config);
      return null;
    } catch (IllegalArgumentException error) {
      return VariantIssue.UNKNOWN_VARIANT;
    }
  }

  public enum VariantIssue {
    GROUP_VARIANT,
    UNKNOWN_VARIANT
  }
}
