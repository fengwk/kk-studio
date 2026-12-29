package fun.fengwk.kkstudio.platform.plugin;

import java.util.List;

/** One personal MCP service, named {@code user:<pluginId>} by the platform. */
public interface PluginMcpServer extends PluginCapability {

  String description();

  List<PluginTool> tools();
}
