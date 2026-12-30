package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.PluginDiscoveryService.Decision;
import fun.fengwk.kkstudio.platform.orchestration.PluginDiscoveryService.Listing;
import fun.fengwk.kkstudio.platform.orchestration.PluginDiscoveryService.Servers;
import fun.fengwk.kkstudio.platform.orchestration.PluginDiscoveryService.Tools;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

@Component
final class PluginListOperation implements ExecutionOperations.Operation {
  private final PluginDiscoveryService discovery;
  private final ObjectMapper json;
  private final SchemaJsonCodec schemas = new SchemaJsonCodec();

  PluginListOperation(PluginDiscoveryService discovery, ObjectMapper json) {
    this.discovery = discovery;
    this.json = json;
  }

  @Override
  public String name() {
    return "mcp.list";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, args, null, null, null, () -> true);
  }

  @Override
  public ExecutionResult execute(
      Execution execution,
      List<String> args,
      String operationId,
      Long executionId,
      PluginTransfer transfer,
      BooleanSupplier authorized) {
    if (args.size() > 1 || transfer != null) {
      return ExecutionOperations.invalid();
    }
    String server = args.isEmpty() ? null : args.getFirst();
    return discovery.discover(execution, server, authorized, listing -> result(server, listing));
  }

  private ExecutionResult result(String server, Listing listing) {
    return switch (listing) {
      case Decision.FORBIDDEN -> ExecutionOperations.forbidden();
      case Decision.UNAVAILABLE -> ExecutionOperations.unavailable();
      case Decision.CREDENTIALS_REQUIRED -> ExecutionOperations.success(
          json, Map.of("issue", "MCP service requires valid plugin credentials"));
      case Decision.HOST_ENABLED -> ExecutionOperations.success(json, Map.of("server", server));
      case Servers servers -> ExecutionOperations.success(
          json,
          Map.of(
              "servers",
              servers.descriptions().entrySet().stream()
                  .map(entry -> serviceEntry(entry.getKey(), entry.getValue()))
                  .toList()));
      case Tools tools -> ExecutionOperations.success(
          json,
          Map.of(
              "server",
              server,
              "tools",
              tools.definitions().stream().map(this::toolEntry).toList()));
    };
  }

  private Map<String, Object> toolEntry(PluginTool.Definition tool) {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("name", tool.name());
    entry.put("description", tool.description());
    entry.put("inputSchema", schemas.encodeNode(tool.inputSchema()));
    if (!tool.fileParameters().isEmpty()) {
      entry.put("fileParameters", tool.fileParameters().stream().sorted().toList());
    }
    return entry;
  }

  private static Map<String, String> serviceEntry(String name, String description) {
    return description == null || description.isBlank()
        ? Map.of("name", name)
        : Map.of("name", name, "description", description);
  }
}
