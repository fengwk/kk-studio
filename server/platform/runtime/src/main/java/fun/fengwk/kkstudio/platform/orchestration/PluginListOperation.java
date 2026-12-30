package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/** Service summaries and exact personal MCP tool discovery for an admitted execution. */
@Component
final class PluginListOperation implements ExecutionOperations.Operation {
  static final String USER_PREFIX = "user:";

  private final PluginCatalogRuntime runtime;
  private final PluginRegistry plugins;
  private final EnvironmentRepository environments;
  private final EnvironmentRegistry connections;
  private final ObjectMapper json;
  private final SchemaJsonCodec schemas = new SchemaJsonCodec();

  PluginListOperation(
      PluginCatalogRuntime runtime,
      PluginRegistry plugins,
      EnvironmentRepository environments,
      EnvironmentRegistry connections,
      ObjectMapper json) {
    this.runtime = runtime;
    this.plugins = plugins;
    this.environments = environments;
    this.connections = connections;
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
    if (!authorized.getAsBoolean()) {
      return ExecutionOperations.forbidden();
    }
    ExecutionResult result =
        args.isEmpty() ? listServices(execution) : listTools(execution, args.getFirst());
    return authorized.getAsBoolean() ? result : ExecutionOperations.forbidden();
  }

  private ExecutionResult listServices(Execution execution) {
    Map<String, Map<String, String>> services = new TreeMap<>();
    var environment = environments.getById(execution.environment());
    if (environment == null || environment.getDeletedAt() != null) {
      return ExecutionOperations.forbidden();
    }
    if (hostEnabled(execution) && environment.getConfigJson() != null) {
      var config = DaemonConfigCodec.read(environment.getConfigJson());
      if (config.getMcpServers() != null) {
        config
            .getMcpServers()
            .forEach(
                (name, server) -> {
                  if (server.isEnabled()) {
                    services.put(name, serviceEntry(name, server.getDescription()));
                  }
                });
      }
    }
    for (var definition : plugins.plugins()) {
      String id = definition.descriptor().pluginId();
      try (var lease = runtime.acquire(execution.actor(), id)) {
        var snapshot = lease.snapshot();
        var service = snapshot.mcpService(id);
        if (service.isPresent()) {
          runtime.requireMcpAccess(execution.actor(), snapshot.configuredPlugins().getFirst());
          String name = USER_PREFIX + id;
          services.put(name, serviceEntry(name, service.orElseThrow().description()));
        }
      } catch (PluginCredentialUnavailableException unavailable) {
        // Unavailable personal services are not visible in summary discovery.
      }
    }
    return ExecutionOperations.success(json, Map.of("servers", services.values()));
  }

  private boolean hostEnabled(Execution execution) {
    return connections
        .find(EnvironmentId.of(execution.environment()))
        .filter(
            connection ->
                connection.isReady(null)
                    && connection.enabledCapabilities() != null
                    && connection.enabledCapabilities().contains("mcp"))
        .isPresent();
  }

  private ExecutionResult listTools(Execution execution, String server) {
    if (!server.startsWith(USER_PREFIX)) {
      var environment = environments.getById(execution.environment());
      if (environment == null
          || environment.getDeletedAt() != null
          || !hostEnabled(execution)
          || environment.getConfigJson() == null) {
        return ExecutionOperations.unavailable();
      }
      var servers = DaemonConfigCodec.read(environment.getConfigJson()).getMcpServers();
      if (servers == null || !servers.containsKey(server) || !servers.get(server).isEnabled()) {
        return ExecutionOperations.unavailable();
      }
      // Admission only: the daemon discovers and invokes the actual environment tools.
      return ExecutionOperations.success(json, Map.of("server", server));
    }
    String id = server.substring(USER_PREFIX.length());
    try (var lease = runtime.acquire(execution.actor(), id)) {
      var snapshot = lease.snapshot();
      var service = snapshot.mcpService(id);
      if (service.isEmpty()) {
        return ExecutionOperations.unavailable();
      }
      runtime.requireMcpAccess(execution.actor(), snapshot.configuredPlugins().getFirst());
      var tools =
          service.orElseThrow().tools().stream()
              .map(tool -> tool.definition())
              .sorted(Comparator.comparing(tool -> tool.name()))
              .map(
                  tool -> {
                    var entry = new LinkedHashMap<String, Object>();
                    entry.put("name", tool.name());
                    entry.put("description", tool.description());
                    entry.put("inputSchema", schemas.encodeNode(tool.inputSchema()));
                    if (!tool.fileParameters().isEmpty()) {
                      entry.put("fileParameters", tool.fileParameters().stream().sorted().toList());
                    }
                    return entry;
                  })
              .toList();
      return ExecutionOperations.success(json, Map.of("server", server, "tools", tools));
    } catch (PluginCredentialUnavailableException unavailable) {
      return ExecutionOperations.success(
          json, Map.of("issue", "MCP service requires valid plugin credentials"));
    } catch (DomainException unavailable) {
      return ExecutionOperations.unavailable();
    }
  }

  private static Map<String, String> serviceEntry(String name, String description) {
    return description == null || description.isBlank()
        ? Map.of("name", name)
        : Map.of("name", name, "description", description);
  }
}
