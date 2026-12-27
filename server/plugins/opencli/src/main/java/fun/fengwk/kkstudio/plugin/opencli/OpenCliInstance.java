package fun.fengwk.kkstudio.plugin.opencli;

import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheck;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.util.Objects;
import java.util.Optional;

/**
 * OpenCLI 插件的运行期实例。
 *
 * <p>按配置创建 Hub Client，{@link #close()} 幂等释放自身资源，不关闭宿主共享资源。它还声明可选的只读连接检查能力，复用同一 Client 的 scoped
 * 认证路径。
 */
final class OpenCliInstance implements PluginInstance {

  private final OpenCliHubClient client;
  private final PluginConnectionCheck connectionCheck;

  private OpenCliInstance(OpenCliHubClient client) {
    this.client = client;
    this.connectionCheck = new OpenCliConnectionCheck(client);
  }

  static OpenCliInstance create(
      OpenCliSettings settings, PluginHttpClient httpClient, PluginContext context) {

    Objects.requireNonNull(context, "context");
    return new OpenCliInstance(
        new OpenCliHubClient(settings, context.credentialAccess(), httpClient));
  }

  @Override
  public Optional<PluginConnectionCheck> connectionCheck() {
    return Optional.of(connectionCheck);
  }

  @Override
  public void close() {
    client.close();
  }
}
