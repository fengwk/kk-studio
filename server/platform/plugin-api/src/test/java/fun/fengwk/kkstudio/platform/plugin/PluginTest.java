package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.platform.plugin.support.OAuthAuthorizationCodeProvider;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Plugin 定义与实例分离：可选认证默认缺席，configure 产出由 Plugin 拥有的可关闭实例。 */
class PluginTest {

  private static final PluginConfigSchema SCHEMA =
      new PluginConfigSchema(new InputSchema(null, Map.of(), Set.of(), false), "{}", Map.of());

  private record MinimalPlugin(PluginAuthSpec authenticationSpec) implements Plugin {

    MinimalPlugin() {
      this(new PluginAuthSpec.None());
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor("acme.plugin", "Display", "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return SCHEMA;
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return new EmptyInstance();
    }
  }

  private static final class EmptyInstance implements PluginInstance {

    private boolean closed;

    @Override
    public void close() {
      closed = true;
    }
  }

  private static final class NoopCredentialAccess implements PluginCredentialAccess {

    @Override
    public PluginCredentialSnapshot resolve() {
      throw new IllegalStateException("not used");
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
      return false;
    }
  }

  @Test
  void optionalAuthenticationCapabilitiesDefaultToEmpty() {
    Plugin plugin = new MinimalPlugin();

    assertEquals("acme.plugin", plugin.descriptor().pluginId());
    assertTrue(plugin.refresher().isEmpty());
    assertEquals(new PluginAuthSpec.None(), plugin.authenticationSpec());
    assertSame(SCHEMA, plugin.configurationSchema());
    assertEquals(Set.of(), plugin.outboundDestinations(new PluginConfig(0, SCHEMA.defaultsJson())));
  }

  @Test
  void interactiveLoginAloneDoesNotRegisterAutomaticCallbackOrRefresh() {
    var manual = mock(AuthProvider.class, CALLS_REAL_METHODS);
    var spec = new PluginAuthSpec.Interactive(List.of(), manual);

    assertNull(spec.provider().callbackUri());
    assertTrue(new MinimalPlugin(spec).refresher().isEmpty());
  }

  @Test
  void interactiveProviderWithRefreshIsUsedAsThePluginRefresher() {
    var provider = mock(OAuthAuthorizationCodeProvider.class);
    var plugin = new MinimalPlugin(new PluginAuthSpec.Interactive(List.of(), provider));

    assertSame(provider, plugin.refresher().orElseThrow());
  }

  /** configure 产出的实例是可关闭的，且未贡献任何能力。 */
  @Test
  void configureProducesCloseableInstance() {
    Plugin plugin = new MinimalPlugin();
    PluginContext context =
        new PluginContext(new NoopCredentialAccess(), mock(PluginResourceGateway.class));

    EmptyInstance instance =
        (EmptyInstance) plugin.configure(new PluginConfig(0, SCHEMA.defaultsJson()), context);

    assertTrue(instance.tools().isEmpty());
    assertFalse(instance.closed);
    instance.close();
    assertTrue(instance.closed);
  }
}
