package fun.fengwk.kkstudio.platform.catalog.tool;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot.ConfiguredPlugin;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** The actor's selectable Direct tools. Discovery never retains instances or looks inside MCP. */
@Slf4j
@Component
public final class DirectPluginToolCatalog {

  private final HarnessCatalog builtins;
  private final PluginRegistry plugins;
  private final PluginCatalogRuntime runtime;

  public DirectPluginToolCatalog(
      HarnessCatalog builtins, PluginRegistry plugins, PluginCatalogRuntime runtime) {
    this.builtins = builtins;
    this.plugins = plugins;
    this.runtime = runtime;
  }

  public Discovery select(Long actor, Collection<String> names) {
    Set<String> external =
        names.stream()
            .filter(ToolDescriptor::isValidName)
            .filter(this::notBuiltin)
            .collect(Collectors.toSet());
    return external.isEmpty()
        ? new Discovery(Map.of(), Set.of())
        : discover(actor, external::contains);
  }

  public Discovery list(Long actor) {
    return discover(actor, name -> true);
  }

  private Discovery discover(Long actor, Predicate<String> selected) {
    Map<String, Entry> tools = new LinkedHashMap<>();
    Set<String> conflicts = new HashSet<>();
    for (var plugin : plugins.plugins()) {
      String id = plugin.descriptor().pluginId();
      List<PluginTool.Definition> definitions;
      ConfiguredPlugin applied;
      try (var lease = runtime.acquire(actor, id)) {
        var snapshot = lease.snapshot();
        definitions =
            snapshot.pluginTools(id).stream()
                .map(PluginTool::definition)
                .filter(definition -> selected.test(definition.name()))
                .toList();
        if (definitions.isEmpty()) {
          continue;
        }
        applied = snapshot.configuredPlugins().getFirst();
        runtime.requireAccess(actor, applied);
      } catch (PluginCredentialUnavailableException unavailable) {
        continue;
      } catch (DomainException unavailable) {
        log.warn("Direct tools are unavailable for plugin {}", id);
        continue;
      }
      for (var definition : definitions) {
        String name = definition.name();
        if (!ToolDescriptor.isValidName(name) || !notBuiltin(name)) {
          log.warn("Rejected invalid or reserved Direct tool name from plugin {}", id);
          continue;
        }
        if (!conflicts.contains(name)
            && tools.putIfAbsent(name, new Entry(id, freeze(actor, applied, definition))) != null) {
          tools.remove(name);
          conflicts.add(name);
          log.warn("Rejected ambiguous Direct tool name {}", name);
        }
      }
    }
    return new Discovery(Collections.unmodifiableMap(tools), Set.copyOf(conflicts));
  }

  private boolean notBuiltin(String name) {
    return builtins.findTool(name).isEmpty();
  }

  public Entry requireCurrent(Long actor, ToolBinding frozen) {
    String name = frozen.descriptor().name();
    Discovery current = select(actor, List.of(name));
    Entry entry = current.tools().get(name);
    if (entry == null) {
      if (current.conflicts().contains(name)) {
        throw changed();
      }
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.NOT_FOUND, "Direct tool is no longer available");
    }
    requireMatch(frozen, entry.binding());
    return entry;
  }

  /** Resolve the exact frozen Direct source again under one lease for the business call. */
  public <T> T withCurrent(Long actor, ToolBinding frozen, Invocation<T> invocation)
      throws InterruptedException {
    String id = requireCurrent(actor, frozen).pluginId();
    try (var lease = runtime.acquire(actor, id)) {
      var snapshot = lease.snapshot();
      var applied = snapshot.configuredPlugins().getFirst();
      var tool =
          snapshot.pluginTools(id).stream()
              .filter(candidate -> candidate.definition().name().equals(frozen.descriptor().name()))
              .findFirst()
              .orElseThrow(DirectPluginToolCatalog::changed);
      return invocation.invoke(
          tool,
          () -> {
            requireMatch(frozen, freeze(actor, applied, tool.definition()));
            runtime.requireAccess(actor, applied);
          });
    }
  }

  private static ToolBinding freeze(
      Long actor, ConfiguredPlugin applied, PluginTool.Definition definition) {
    var plugin = applied.descriptor();
    // The descriptor already carries the full model schema; keep non-model file declarations here.
    var source =
        JsonNodeFactory.instance
            .arrayNode()
            .add(actor.toString())
            .add(plugin.pluginId())
            .add(plugin.version())
            .add(Long.toString(applied.config().revision()));
    var fileParameters = source.addArray();
    definition.fileParameters().stream().sorted().forEach(fileParameters::add);
    var descriptor =
        new ToolDescriptor(
            definition.name(),
            definition.description(),
            definition.name(),
            definition.inputSchema(),
            ToolSideEffect.NON_IDEMPOTENT,
            Duration.ZERO);
    return new ToolBinding(
        new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
        EnvironmentSupport.NONE,
        null,
        null,
        null,
        JsonValues.write(source));
  }

  private static void requireMatch(ToolBinding frozen, ToolBinding current) {
    if (!frozen.equals(current)) {
      throw changed();
    }
  }

  private static ToolBindingMismatchException changed() {
    return new ToolBindingMismatchException(
        ToolBindingMismatchException.Reason.MISMATCH, "Direct tool source or definition changed");
  }

  public record Discovery(Map<String, Entry> tools, Set<String> conflicts) {}

  public record Entry(String pluginId, ToolBinding binding) {}

  @FunctionalInterface
  public interface Invocation<T> {
    T invoke(PluginTool tool, Runnable recheck) throws InterruptedException;
  }
}
