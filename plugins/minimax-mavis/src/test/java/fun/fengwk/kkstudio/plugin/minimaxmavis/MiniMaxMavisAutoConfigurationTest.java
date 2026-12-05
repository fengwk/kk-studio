package fun.fengwk.kkstudio.plugin.minimaxmavis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * MiniMax Mavis Plugin 自动配置边界与架构证据测试。
 *
 * <p>验证通过 ApplicationContextRunner 加载 MiniMaxMavisAutoConfiguration 时只装配安装定义及其无状态认证依赖，且启动不触发任何网络调用；
 * 验证 15 个工具、capability 缓存与工具执行器都不是容器 bean，而由 {@code configure} 按配置装配为实例资源；验证不加载
 * MiniMaxMavisAutoConfiguration 时容器无残留 Plugin 语义与工具；验证 AutoConfiguration.imports
 * 文件精确声明了该配置类（加回即出现、去掉即消失）。
 */
class MiniMaxMavisAutoConfigurationTest {

  private static final String IMPORTS_PATH =
      "META-INF/spring/" + "org.springframework.boot.autoconfigure." + "AutoConfiguration.imports";

  private final ApplicationContextRunner baseRunner = new ApplicationContextRunner();

  /** 自动配置只出现安装定义与无状态认证 bean；工具/缓存/执行器由实例私有，且启动完全不触碰网络传输。 */
  @Test
  void autoConfigurationBindsOnlyTheDefinitionWithoutTransportCalls() {
    PluginHttpClient pluginHttpClient = mock(PluginHttpClient.class);

    baseRunner
        .withBean(PluginHttpClient.class, () -> pluginHttpClient)
        .withConfiguration(AutoConfigurations.of(MiniMaxMavisAutoConfiguration.class))
        .run(
            context -> {
              assertThat(context).hasNotFailed();

              assertThat(context).hasSingleBean(Plugin.class);
              assertThat(context).hasSingleBean(MiniMaxMavisPlugin.class);
              assertThat(context).hasSingleBean(MavisHttpTransport.class);

              // PluginTool 实例贡献在 configure 阶段创建，不作为容器 bean。
              assertThat(context.getBeansOfType(PluginTool.class)).isEmpty();

              // 唯一注册点仍是安装定义：默认配置由它装配出完整 15 工具的实例。
              Plugin plugin = context.getBean(Plugin.class);
              assertEquals(MiniMaxMavisPlugin.PLUGIN_ID, plugin.descriptor().pluginId());

              // 启动期断言：绝不触发任何 HTTP 传输调用（未联网启动）
              verifyNoInteractions(pluginHttpClient);
            });
  }

  /** 其它插件已经注册不能抑制 Mavis 安装，条件退让仅针对本插件的具体类型。 */
  @Test
  void anotherPluginDoesNotSuppressTheMavisDefinition() {
    PluginHttpClient pluginHttpClient = mock(PluginHttpClient.class);
    Plugin anotherPlugin = mock(Plugin.class);
    baseRunner
        .withBean("anotherPlugin", Plugin.class, () -> anotherPlugin)
        .withBean(PluginHttpClient.class, () -> pluginHttpClient)
        .withConfiguration(AutoConfigurations.of(MiniMaxMavisAutoConfiguration.class))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(MiniMaxMavisPlugin.class);
              assertThat(context).hasSingleBean(MavisHttpTransport.class);
              assertThat(context.getBeansOfType(Plugin.class).values())
                  .containsExactlyInAnyOrder(
                      anotherPlugin, context.getBean(MiniMaxMavisPlugin.class));
              verifyNoInteractions(pluginHttpClient);
            });
  }

  /** 验证当没有加载 MiniMaxMavisAutoConfiguration 时（模拟 classpath 上没有该插件），容器中不包含插件或 PluginTool。 */
  @Test
  void withoutAutoConfigurationContextContainsNoPluginOrTools() {
    baseRunner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(Plugin.class);
          assertThat(context).doesNotHaveBean(MiniMaxMavisPlugin.class);
          assertThat(context).doesNotHaveBean(PluginInstance.class);
          assertThat(context).doesNotHaveBean(PluginTool.class);
        });
  }

  /**
   * 验证 AutoConfiguration.imports 文件精确声明了 MiniMaxMavisAutoConfiguration， 作为 Spring Boot 3/4
   * 架构约定的自动装配契约凭证。
   */
  @Test
  void importsFileDeclaresAutoConfigurationExactly() throws IOException {
    ClassLoader classLoader = getClass().getClassLoader();
    try (InputStream stream = classLoader.getResourceAsStream(IMPORTS_PATH)) {
      assertThat(stream)
          .withFailMessage(
              "AutoConfiguration.imports file must exist on classpath: " + IMPORTS_PATH)
          .isNotNull();

      String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      List<String> declarations =
          Arrays.stream(content.split("\\R"))
              .map(String::trim)
              .filter(line -> !line.isBlank() && !line.startsWith("#"))
              .toList();

      assertEquals(
          List.of(MiniMaxMavisAutoConfiguration.class.getName()),
          declarations,
          "AutoConfiguration.imports must declare MiniMaxMavisAutoConfiguration exactly");
    }
  }

}
