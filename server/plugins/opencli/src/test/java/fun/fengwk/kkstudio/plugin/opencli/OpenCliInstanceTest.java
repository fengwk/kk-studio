package fun.fengwk.kkstudio.plugin.opencli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

/** {@link OpenCliInstance} 运行期实例契约、连接检查与幂等释放测试。 */
class OpenCliInstanceTest {

  @Test
  void createInstanceAndVerifyConnectionCheck() {
    OpenCliSettings settings = OpenCliTestSettings.defaults();
    PluginCredentialAccess credentialAccess = mock(PluginCredentialAccess.class);
    PluginContext context = new PluginContext(credentialAccess, mock(PluginResourceGateway.class));

    OpenCliInstance instance =
        OpenCliInstance.create(settings, mock(PluginHttpClient.class), context);

    assertNotNull(instance);

    // 显式只读连接检查能力声明在实例上，且复用同一 Client（不是按 pluginId 硬编码）
    assertTrue(instance.connectionCheck().isPresent());
    assertThat(instance.connectionCheck().orElseThrow()).isInstanceOf(OpenCliConnectionCheck.class);

    // 幂等释放
    instance.close();
    instance.close();
  }

  @Test
  void nullArgumentsThrow() {
    OpenCliSettings settings = OpenCliTestSettings.defaults();
    PluginCredentialAccess credentialAccess = mock(PluginCredentialAccess.class);
    PluginContext context = new PluginContext(credentialAccess, mock(PluginResourceGateway.class));

    assertThatThrownBy(() -> OpenCliInstance.create(null, mock(PluginHttpClient.class), context))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("settings");

    assertThatThrownBy(() -> OpenCliInstance.create(settings, mock(PluginHttpClient.class), null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("context");
  }
}
