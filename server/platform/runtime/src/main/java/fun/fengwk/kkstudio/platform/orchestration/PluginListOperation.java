package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Lists only tools contributed by plugins configured for the admitted actor. */
@Component
final class PluginListOperation implements ExecutionOperations.Operation {
  private final PluginCatalogRuntime runtime;
  private final PluginRegistry plugins;
  private final ObjectMapper json;
  private final SchemaJsonCodec schemas = new SchemaJsonCodec();

  PluginListOperation(PluginCatalogRuntime runtime, PluginRegistry plugins, ObjectMapper json) {
    this.runtime = runtime;
    this.plugins = plugins;
    this.json = json;
  }

  @Override
  public String name() {
    return "plugin.list";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    if (args.size() > 1) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    String filter = args.isEmpty() ? null : args.getFirst();
    List<Map<String, Object>> tools = new ArrayList<>();
    if (filter != null && plugins.find(filter).isEmpty()) {
      return result(tools);
    }
    PluginCatalogRuntime.Lease lease;
    try {
      lease =
          filter == null
              ? runtime.acquire(execution.actor())
              : runtime.acquire(execution.actor(), filter);
    } catch (DomainException error) {
      if (error.code() == DomainErrorCode.NOT_FOUND) {
        return result(tools);
      }
      throw error;
    }
    try (lease) {
      for (var plugin : lease.snapshot().configuredPlugins()) {
        String pluginId = plugin.descriptor().pluginId();
        for (PluginTool tool : lease.snapshot().pluginTools(pluginId)) {
          var entry = new LinkedHashMap<String, Object>();
          entry.put("target", pluginId);
          entry.put("name", tool.definition().name());
          entry.put("description", tool.definition().description());
          entry.put("inputSchema", schemas.encodeNode(tool.definition().inputSchema()));
          tools.add(entry);
        }
      }
    }
    return result(tools);
  }

  private ExecutionResult result(List<Map<String, Object>> tools) {
    return ExecutionOperations.success(json, Map.of("tools", tools));
  }
}
