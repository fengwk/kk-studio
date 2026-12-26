package fun.fengwk.kkstudio.plugin.opencli;

import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheck;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenCLI 插件的运行期实例。
 *
 * <p>按配置创建 Hub Client，{@link #close()} 幂等释放自身资源，不关闭宿主共享资源。它还声明可选的只读连接检查能力，复用同一 Client 的 scoped
 * 认证路径。
 */
final class OpenCliInstance implements PluginInstance {

  private final OpenCliHubClient client;
  private final PluginConnectionCheck connectionCheck;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private OpenCliInstance(OpenCliHubClient client, PluginConnectionCheck connectionCheck) {
    this.client = client;
    this.connectionCheck = connectionCheck;
  }

  static OpenCliInstance create(
      OpenCliSettings settings, PluginHttpClient httpClient, PluginContext context) {

    Objects.requireNonNull(settings, "settings");

    Objects.requireNonNull(httpClient, "httpClient");
    Objects.requireNonNull(context, "context");

    OpenCliHubClient client =
        new OpenCliHubClient(settings, context.credentialAccess(), httpClient);
    return new OpenCliInstance(client, new OpenCliConnectionCheck(client));
  }

  @Override
  public Optional<PluginConnectionCheck> connectionCheck() {
    return Optional.of(connectionCheck);
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      client.close();
    }
  }
}
