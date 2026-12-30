package fun.fengwk.kkstudio.platform.testing;

import static org.mockito.Mockito.mock;

import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.List;

/** An empty Direct layer for tests that only configure the fixed tool catalog. */
public final class TestDirectTools {

  private TestDirectTools() {}

  public static DirectPluginToolCatalog noPlugins(HarnessCatalog builtins) {
    return new DirectPluginToolCatalog(
        builtins, new PluginRegistry(List.of()), mock(PluginCatalogRuntime.class));
  }
}
