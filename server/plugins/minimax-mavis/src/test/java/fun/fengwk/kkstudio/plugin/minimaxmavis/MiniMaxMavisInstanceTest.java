package fun.fengwk.kkstudio.plugin.minimaxmavis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;

import java.util.concurrent.atomic.AtomicInteger;

/** Verifies the instance freezes ordered PluginTool contributions and stays inert during setup. */
class MiniMaxMavisInstanceTest {

  @Test
  void enabledInstanceFreezesFifteenOrderedToolsWithoutExternalCalls() {
    MavisClient client = mock(MavisClient.class);
    MiniMaxMavisPlugin plugin = plugin(client);
    CountingCredentialAccess credentials = new CountingCredentialAccess();
    PluginContext context = context(credentials);

    PluginInstance instance =
        plugin.configure(new PluginConfig(0, plugin.configurationSchema().defaultsJson()), context);
    var tools = instance.contributions(PluginTool.class);

    assertEquals(15, tools.size());
    for (int i = 0; i < MavisCapability.values().length; i++) {
      assertEquals(MavisCapability.values()[i].toolName(), tools.get(i).definition().name());
    }
    assertEquals(15, instance.contributions(Object.class).size());
    assertThrows(UnsupportedOperationException.class, () -> tools.add(null));
    assertEquals(0, credentials.resolveCount());
    verifyNoInteractions(client);
    instance.close();
  }

  @Test
  void disabledInstanceHasNoTools() {
    MavisClient client = mock(MavisClient.class);
    MiniMaxMavisPlugin plugin = plugin(client);
    CountingCredentialAccess credentials = new CountingCredentialAccess();
    PluginInstance instance =
        plugin.configure(new PluginConfig(3, "{\"enabled\":false}"), context(credentials));

    assertTrue(instance.contributions(PluginTool.class).isEmpty());
    assertEquals(0, credentials.resolveCount());
    verifyNoInteractions(client);
  }

  @Test
  void configureRejectsConfigurationOutsideSchema() {
    MiniMaxMavisPlugin plugin = plugin(mock(MavisClient.class));
    PluginContext context = context(new CountingCredentialAccess());
    assertThrows(
        IllegalArgumentException.class,
        () -> plugin.configure(new PluginConfig(1, "{\"unknown\":true}"), context));
    assertThrows(
        IllegalArgumentException.class,
        () -> plugin.configure(new PluginConfig(1, "{\"enabled\":\"true\"}"), context));
  }

  private static MiniMaxMavisPlugin plugin(MavisClient client) {
    return new MiniMaxMavisPlugin(
        client, new MiniMaxMavisAuthHandler(client), new MiniMaxMavisCredentialRefresher(client));
  }

  private static PluginContext context(PluginCredentialAccess credentials) {
    return new PluginContext(
        credentials,
        mock(PluginResourceGateway.class),
        mock(PluginPromptTasks.class),
        mock(PluginPromptResources.class));
  }

  private static final class CountingCredentialAccess implements PluginCredentialAccess {
    private final AtomicInteger resolves = new AtomicInteger();

    @Override
    public PluginCredentialSnapshot resolve() {
      resolves.incrementAndGet();
      throw new IllegalStateException("configure must not resolve credentials");
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
      return false;
    }

    int resolveCount() {
      return resolves.get();
    }
  }
}
