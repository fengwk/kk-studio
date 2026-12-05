package fun.fengwk.kkstudio.platform.pluginhost.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

class PluginToolServiceTest {

  private static final PluginTool.Definition DEFINITION =
      new PluginTool.Definition(
          "search", "Search", new InputSchema(null, Map.of(), Set.of(), false));

  @Test
  void listsDefinitionsAndRoutesCallsOnlyWithinTheRequestedPlugin() throws InterruptedException {
    PluginTool alpha = tool();
    PluginTool beta = tool();
    PluginTool.Request request = new PluginTool.Request("operation-1", "{}", UUID.randomUUID());
    PluginTool.Result failure = PluginTool.Result.failure("upstream rejected request");
    when(beta.execute(request)).thenReturn(failure);
    try (var runtime = runtime(plugin("alpha", instance(alpha)), plugin("beta", instance(beta)))) {
      var service = new PluginToolService(runtime);
      assertEquals(List.of(DEFINITION), service.list("alpha"));
      assertTrue(service.list("missing").isEmpty());
      assertThrows(
          NoSuchElementException.class, () -> service.execute("missing", "search", request));
      assertThrows(NoSuchElementException.class, () -> service.execute("beta", "other", request));
      assertSame(failure, service.execute("beta", "search", request));
      verify(beta).execute(request);
      // The same name exists in alpha, but none of the calls should reach it.
      verify(alpha, never()).execute(any());
    }
  }

  @Test
  void keepsTheInstanceLeasedUntilInterruptedExecutionUnwinds() throws InterruptedException {
    PluginTool tool = tool();
    PluginInstance instance = instance(tool);
    try (var runtime = runtime(plugin("alpha", instance))) {
      var service = new PluginToolService(runtime);
      var request = new PluginTool.Request("operation-2", "{}", null);
      var interrupted = new InterruptedException();
      when(tool.execute(request))
          .thenAnswer(
              call -> {
                // Retiring the runtime inside execution must not close the leased instance yet.
                runtime.close();
                verify(instance, never()).close();
                throw interrupted;
              });
      assertSame(
          interrupted,
          assertThrows(
              InterruptedException.class, () -> service.execute("alpha", "search", request)));
      verify(instance).close();
    }
  }

  private static PluginTool tool() {
    PluginTool tool = mock(PluginTool.class);
    when(tool.definition()).thenReturn(DEFINITION);
    return tool;
  }

  private static PluginInstance instance(PluginTool tool) {
    PluginInstance instance = mock(PluginInstance.class);
    when(instance.contributions(PluginTool.class)).thenReturn(List.of(tool));
    return instance;
  }

  private static Plugin plugin(String id, PluginInstance instance) {
    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(id, id, "1.0.0"));
    when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
    when(plugin.authHandler()).thenReturn(Optional.empty());
    when(plugin.configurationSchema()).thenReturn(TestPluginFixtures.EMPTY_SCHEMA);
    when(plugin.configure(any(), any())).thenReturn(instance);
    return plugin;
  }

  private static PluginCatalogRuntime runtime(Plugin... plugins) {
    var repository = mock(PluginConfigurationRepository.class);
    List<Plugin> installed = List.of(plugins);
    var configurations =
        installed.stream()
            .map(plugin -> new PluginConfigurationRow(plugin.descriptor().pluginId(), 1L, "{}"))
            .toList();
    when(repository.findAll()).thenReturn(configurations);
    var runtime =
        new PluginCatalogRuntime(
            new PluginRegistry(installed),
            repository,
            (plugin, config) ->
                new PluginContext(
                    mock(PluginCredentialAccess.class),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty()),
            List.of(),
            snapshot -> snapshot);
    runtime.refresh();
    return runtime;
  }
}
