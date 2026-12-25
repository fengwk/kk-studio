package fun.fengwk.kkstudio.plugin.opencli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.util.List;

/** {@link OpenCliInstance} 运行期实例契约、双适配器装配与幂等释放测试。 */
class OpenCliInstanceTest {

  @Test
  void createInstanceAndVerifyContributions() {
    OpenCliSettings settings = OpenCliTestSettings.defaults();
    PluginCredentialAccess credentialAccess = mock(PluginCredentialAccess.class);
    PluginContext context =
        new PluginContext(
            credentialAccess,
            mock(PluginResourceGateway.class),
            mock(PluginPromptTasks.class),
            mock(PluginPromptResources.class));

    OpenCliInstance instance =
        OpenCliInstance.create(
            settings, JsonMapper.builder().build(), mock(PluginHttpClient.class), context);

    assertNotNull(instance);

    List<CanvasFunctionAdapter> adapters = instance.contributions(CanvasFunctionAdapter.class);
    assertEquals(2, adapters.size());
    assertThat(adapters.get(0)).isInstanceOf(GptImage2CanvasFunctionAdapter.class);
    assertThat(adapters.get(1)).isInstanceOf(SeedanceCanvasFunctionAdapter.class);

    // 适配器列表冻结不可变
    assertThatThrownBy(() -> adapters.add(mock(CanvasFunctionAdapter.class)))
        .isInstanceOf(UnsupportedOperationException.class);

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
    PluginContext context =
        new PluginContext(
            credentialAccess,
            mock(PluginResourceGateway.class),
            mock(PluginPromptTasks.class),
            mock(PluginPromptResources.class));

    assertThatThrownBy(
            () ->
                OpenCliInstance.create(
                    null, JsonMapper.builder().build(), mock(PluginHttpClient.class), context))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("settings");

    assertThatThrownBy(
            () -> OpenCliInstance.create(settings, null, mock(PluginHttpClient.class), context))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("mapper");

    assertThatThrownBy(
            () ->
                OpenCliInstance.create(
                    settings, JsonMapper.builder().build(), mock(PluginHttpClient.class), null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("context");
  }
}
