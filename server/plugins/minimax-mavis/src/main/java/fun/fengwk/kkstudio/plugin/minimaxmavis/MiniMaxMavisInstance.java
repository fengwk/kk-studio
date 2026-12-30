package fun.fengwk.kkstudio.plugin.minimaxmavis;

import fun.fengwk.kkstudio.platform.plugin.PluginCapability;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginMcpServer;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

/** MiniMax Mavis 的运行期实例；启用时冻结 15 个有序 PluginTool 贡献。 */
final class MiniMaxMavisInstance implements PluginInstance {

  /** 每实例并发上限；请求按 MavisCapability 声明的 HTTP 超时执行，满载时立即拒绝。 */
  private static final int TOOL_CONCURRENCY = 8;

  private final List<PluginCapability> capabilities;

  private MiniMaxMavisInstance(List<PluginTool> tools) {
    this.capabilities = tools.isEmpty() ? List.of() : List.of(new MavisMcpServer(tools));
  }

  static MiniMaxMavisInstance disabled() {
    return new MiniMaxMavisInstance(List.of());
  }

  static MiniMaxMavisInstance enabled(MavisClient client, PluginContext context) {
    MiniMaxMavisCapabilityCache capabilityCache = new MiniMaxMavisCapabilityCache(client);
    MiniMaxMavisResourceAccess resourceAccess =
        new MiniMaxMavisResourceAccess(context.resourceGateway());
    Semaphore callPermits = new Semaphore(TOOL_CONCURRENCY);
    List<PluginTool> tools = new ArrayList<>(MavisCapability.values().length);
    for (MavisCapability capability : MavisCapability.values()) {
      tools.add(
          new MiniMaxMavisTool(
              capability,
              MavisToolDefinitions.load(capability),
              context.credentialAccess(),
              client,
              capabilityCache,
              resourceAccess,
              callPermits));
    }
    return new MiniMaxMavisInstance(tools);
  }

  @Override
  public List<PluginCapability> capabilities() {
    return capabilities;
  }

  private record MavisMcpServer(List<PluginTool> tools) implements PluginMcpServer {
    private MavisMcpServer {
      tools = List.copyOf(tools);
    }

    @Override
    public String description() {
      return "Web search, page extraction and media tools";
    }
  }

  @Override
  public void close() {
    // No instance-owned resources require closing.
  }
}
