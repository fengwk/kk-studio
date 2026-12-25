package fun.fengwk.kkstudio.plugin.comfyui;

import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * ComfyUI 插件的运行期实例：按一次配置装配一个共享客户端与每个冻结工作流各自的 adapter。
 *
 * <p>运行期 HTTP 客户端由宿主注入并由宿主管理；停用或没有工作流时不贡献任何能力。
 */
final class ComfyuiInstance implements PluginInstance {

  private final List<CanvasFunctionAdapter> canvasAdapters;

  private ComfyuiInstance(List<CanvasFunctionAdapter> canvasAdapters) {
    this.canvasAdapters = canvasAdapters;
  }

  static ComfyuiInstance create(
      ComfyuiSettings settings,
      ObjectMapper mapper,
      PluginHttpClient httpClient,
      PluginContext context) {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(mapper, "mapper");
    Objects.requireNonNull(context, "context");
    if (!settings.enabled() || settings.workflows().isEmpty()) {
      return new ComfyuiInstance(List.of());
    }
    StandardComfyuiClient client =
        new StandardComfyuiClient(
            settings.baseUrl(),
            settings.authMode(),
            Duration.ofMillis(settings.connectTimeoutMillis()),
            Duration.ofMillis(settings.requestTimeoutMillis()),
            mapper,
            context.credentialAccess(),
            httpClient);
    List<CanvasFunctionAdapter> adapters = new ArrayList<>(settings.workflows().size());
    for (ComfyuiWorkflow workflow : settings.workflows()) {
      adapters.add(
          new ComfyuiCanvasFunctionAdapter(
              settings, workflow, client, context.promptTasks(), context.promptResources()));
    }
    return new ComfyuiInstance(List.copyOf(adapters));
  }

  @Override
  public <T> List<T> contributions(Class<T> type) {
    return PluginInstance.contributionsOf(type, canvasAdapters);
  }

  @Override
  public void close() {
    // The injected PluginHttpClient is owned by the host, not by this instance.
  }
}
