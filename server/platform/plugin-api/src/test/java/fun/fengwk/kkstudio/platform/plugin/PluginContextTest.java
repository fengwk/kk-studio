package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

class PluginContextTest {

  @Test
  void keepsBothHostPorts() {
    PluginCredentialAccess access = new NoopCredentialAccess();

    PluginResourceGateway gateway = mock(PluginResourceGateway.class);
    PluginContext bound = new PluginContext(access, gateway);
    assertSame(access, bound.credentialAccess());
    assertSame(gateway, bound.resourceGateway());
  }

  @Test
  void rejectsNullFields() {
    PluginCredentialAccess access = new NoopCredentialAccess();

    assertThrows(
        NullPointerException.class,
        () -> new PluginContext(null, mock(PluginResourceGateway.class)));
    assertThrows(NullPointerException.class, () -> new PluginContext(access, null));
  }

  private static final class NoopCredentialAccess implements PluginCredentialAccess {

    @Override
    public PluginCredentialSnapshot resolve() {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
      return false;
    }
  }

  @Test
  void recordComponentsKeepStableOrder() {
    var components = PluginContext.class.getRecordComponents();

    assertEquals(2, components.length);
    assertEquals("credentialAccess", components[0].getName());
    assertEquals("resourceGateway", components[1].getName());
  }
}
