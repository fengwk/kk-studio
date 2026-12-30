package fun.fengwk.kkstudio.platform.plugin;

import java.util.List;
import java.util.Optional;

/**
 * {@link Plugin#configure(PluginConfig, PluginContext)} 产出的、由单个 Plugin 拥有的运行期实例。
 *
 * <p>实例是它所持资源的唯一所有者：{@link #close()} 只释放实例自己创建的资源，绝不关闭注入的 宿主资源（共享 client、transport、资源网关等）。
 */
public interface PluginInstance extends AutoCloseable {

  /** Top-level contributions, frozen when the instance is configured. */
  default List<PluginCapability> capabilities() {
    return List.of();
  }

  /** Direct tools only. MCP tools are not top-level contributions. */
  default List<PluginTool> tools() {
    return capabilities().stream()
        .filter(PluginTool.class::isInstance)
        .map(PluginTool.class::cast)
        .toList();
  }

  /**
   * 本实例可选声明的显式只读连接检查能力；未声明时为 {@link Optional#empty()}。
   *
   * <p>宿主只在一次显式管理面检查请求内调用它，绝不因此重新 configure 或另建实例。
   */
  default Optional<PluginConnectionCheck> connectionCheck() {
    return capabilities().stream()
        .filter(PluginConnectionCheck.class::isInstance)
        .map(PluginConnectionCheck.class::cast)
        .findFirst();
  }

  /** 释放实例拥有的资源；不抛 checked exception。 */
  @Override
  void close();
}
