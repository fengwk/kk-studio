package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** The admitted actor's personal services and the current environment's enabled MCP servers. */
@Service
final class PluginDiscoveryService {
  static final String USER_PREFIX = "user:";

  sealed interface Listing {}

  record Servers(Map<String, String> descriptions) implements Listing {}

  record Tools(List<PluginTool.Definition> definitions) implements Listing {}

  enum Decision implements Listing {
    FORBIDDEN,
    UNAVAILABLE,
    CREDENTIALS_REQUIRED,
    HOST_ENABLED
  }

  private final PluginCatalogRuntime runtime;
  private final PluginRegistry plugins;
  private final EnvironmentRepository environments;
  private final EnvironmentRegistry connections;

  PluginDiscoveryService(
      PluginCatalogRuntime runtime,
      PluginRegistry plugins,
      EnvironmentRepository environments,
      EnvironmentRegistry connections) {
    this.runtime = runtime;
    this.plugins = plugins;
    this.environments = environments;
    this.connections = connections;
  }

  /** Recheck the execution after projecting even a large catalog, before exposing it. */
  <T> T discover(
      Execution execution,
      String server,
      BooleanSupplier authorized,
      Function<Listing, T> project) {
    if (!authorized.getAsBoolean()) {
      return project.apply(Decision.FORBIDDEN);
    }
    T result;
    if (server == null) {
      result = project.apply(listServices(execution));
    } else if (server.startsWith(USER_PREFIX)) {
      result = personalTools(execution.actor(), server.substring(USER_PREFIX.length()), project);
    } else {
      result = project.apply(hostAdmission(execution, server));
    }
    return authorized.getAsBoolean() ? result : project.apply(Decision.FORBIDDEN);
  }

  private Listing listServices(Execution execution) {
    Map<String, String> services = new TreeMap<>();
    var environment = environments.getById(execution.environment());
    if (environment == null || environment.getDeletedAt() != null) {
      return Decision.FORBIDDEN;
    }
    if (hostEnabled(execution) && environment.getConfigJson() != null) {
      var config = DaemonConfigCodec.read(environment.getConfigJson());
      if (config.getMcpServers() != null) {
        config
            .getMcpServers()
            .forEach(
                (name, server) -> {
                  if (server.isEnabled()) {
                    services.put(name, server.getDescription());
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
          runtime.requireAccess(execution.actor(), snapshot.configuredPlugins().getFirst());
          services.put(USER_PREFIX + id, service.orElseThrow().description());
        }
      } catch (PluginCredentialUnavailableException unavailable) {
        // Unavailable personal services are not visible in summary discovery.
      }
    }
    return new Servers(services);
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

  private Decision hostAdmission(Execution execution, String server) {
    var environment = environments.getById(execution.environment());
    if (environment == null
        || environment.getDeletedAt() != null
        || !hostEnabled(execution)
        || environment.getConfigJson() == null) {
      return Decision.UNAVAILABLE;
    }
    var servers = DaemonConfigCodec.read(environment.getConfigJson()).getMcpServers();
    // Admission only: the daemon discovers and invokes the actual environment tools.
    return servers != null && servers.containsKey(server) && servers.get(server).isEnabled()
        ? Decision.HOST_ENABLED
        : Decision.UNAVAILABLE;
  }

  private <T> T personalTools(Long actor, String id, Function<Listing, T> project) {
    try (var lease = runtime.acquire(actor, id)) {
      var snapshot = lease.snapshot();
      var service = snapshot.mcpService(id);
      if (service.isEmpty()) {
        return project.apply(Decision.UNAVAILABLE);
      }
      runtime.requireAccess(actor, snapshot.configuredPlugins().getFirst());
      return project.apply(
          new Tools(
              service.orElseThrow().tools().stream()
                  .map(PluginTool::definition)
                  .sorted(Comparator.comparing(PluginTool.Definition::name))
                  .toList()));
    } catch (PluginCredentialUnavailableException unavailable) {
      return project.apply(Decision.CREDENTIALS_REQUIRED);
    } catch (DomainException unavailable) {
      return project.apply(Decision.UNAVAILABLE);
    }
  }
}
