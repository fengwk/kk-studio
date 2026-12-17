package fun.fengwk.kkstudio.canvas.function;

import java.util.Objects;

/**
 * 一次 Canvas Function 执行冻结的完整函数定义（名称、说明、args schema、输出计划与引用限制）。
 *
 * <p>执行前从当前目录租用中取回同名函数，并要求定义完全一致；函数已移除或定义已变化时拒绝，绝不按新定义执行旧输入。
 */
public record CanvasFunctionBinding(
    CanvasFunctionDefinition definition,
    String pluginId,
    long pluginConfigRevision,
    String pluginConfigFingerprint) {

  public CanvasFunctionBinding {
    Objects.requireNonNull(definition, "definition");
    if (pluginId == null
        ? pluginConfigRevision != 0 || pluginConfigFingerprint != null
        : pluginId.isBlank()
            || pluginConfigRevision < 0
            || pluginConfigFingerprint == null
            || !pluginConfigFingerprint.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("invalid Canvas Function plugin binding");
    }
  }

  public CanvasFunctionBinding(CanvasFunctionDefinition definition) {
    this(definition, null, 0, null);
  }

  /** 已提交任务允许定义变化，但不能使用另一插件或配置代次查询原任务。 */
  public boolean samePluginConfiguration(CanvasFunctionBinding other) {
    return Objects.equals(pluginId, other.pluginId)
        && pluginConfigRevision == other.pluginConfigRevision
        && Objects.equals(pluginConfigFingerprint, other.pluginConfigFingerprint);
  }
}
