package fun.fengwk.kkstudio.platform.plugin;

import java.net.URI;
import java.util.Optional;
import java.util.Set;

/**
 * 构建期 Plugin SPI：一个可选 JAR 向 Platform 声明安装身份、受控配置、认证交互与运行期实例装配方式。
 *
 * <p>实现必须由 Plugin JAR 自己的 Spring Boot auto-configuration 注册为 bean；Platform 只收集容器中的实现，不扫描目录、不加载外部
 * classloader， 因此没有对应 JAR 就没有 descriptor、管理动作、后台任务与 Tool。
 *
 * <p>本接口区分「安装期定义」与「运行期实例」：{@link #configure(PluginConfig, PluginContext)} 按一次配置产出一个由 Plugin 拥有、可关闭的
 * {@link PluginInstance}，它是 Plugin 的工具与实例资源的唯一所有者。Plugin 通过 {@link PluginContext} 接触 Platform：只能读取本
 * Plugin 的凭据快照与调用期作废，不持有 repository、lease 或任何 DTO。
 */
public interface Plugin {

  /** 安装身份；{@code pluginId} 全局唯一且不可变。 */
  PluginDescriptor descriptor();

  /** 受控配置契约：普通值 schema、默认值声明与秘密字段说明。 */
  PluginConfigSchema configurationSchema();

  /** 安装期认证交互声明。 */
  PluginAuthSpec authenticationSpec();

  /** 按一次配置装配一个由本 Plugin 拥有、可关闭的运行期实例，不得执行网络 I/O。 */
  PluginInstance configure(PluginConfig config, PluginContext context);

  /**
   * Returns the configured URLs an enabled plugin sends requests to.
   *
   * <p>Must depend only on the configuration values and perform no network I/O.
   *
   * @throws IllegalArgumentException if a destination field is invalid
   */
  default Set<URI> outboundDestinations(PluginConfig config) {
    return Set.of();
  }

  /** A provider can supply refresh itself, or the plugin can declare a separate refresher. */
  default Optional<PluginCredentialRefresher> refresher() {
    if (authenticationSpec() instanceof PluginAuthSpec.Interactive interactive
        && interactive.provider() instanceof PluginCredentialRefresher refresher) {
      return Optional.of(refresher);
    }
    return Optional.empty();
  }
}
