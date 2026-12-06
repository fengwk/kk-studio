package fun.fengwk.kkstudio.canvas.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

class CanvasFunctionBindingTest {

  private static final CanvasFunctionDefinition DEFINITION =
      CanvasFunctionCatalogTest.function("preview");
  private static final String FINGERPRINT = "a".repeat(64);

  /** 独立函数不带插件身份，仍须冻结定义。 */
  @Test
  void standaloneBindingHasNoPluginConfiguration() {
    CanvasFunctionBinding standalone = new CanvasFunctionBinding(DEFINITION);
    assertEquals(new CanvasFunctionBinding(DEFINITION, null, 0, null), standalone);
    assertTrue(standalone.samePluginConfiguration(new CanvasFunctionBinding(DEFINITION)));
    assertFalse(
        standalone.samePluginConfiguration(
            new CanvasFunctionBinding(DEFINITION, "plugin", 0, FINGERPRINT)));
    assertThrows(NullPointerException.class, () -> new CanvasFunctionBinding(null));
  }

  /** 拒绝不完整的插件身份以及不符合持久化契约的配置指纹。 */
  @ParameterizedTest
  @MethodSource("invalidConfigurations")
  void rejectsInvalidPluginConfiguration(String pluginId, long revision, String fingerprint) {
    assertThrows(
        IllegalArgumentException.class,
        () -> new CanvasFunctionBinding(DEFINITION, pluginId, revision, fingerprint));
  }

  static Stream<Arguments> invalidConfigurations() {
    return Stream.of(
        Arguments.of(null, 1L, null),
        Arguments.of(null, 0L, FINGERPRINT),
        Arguments.of(" ", 0L, FINGERPRINT),
        Arguments.of("plugin", -1L, FINGERPRINT),
        Arguments.of("plugin", 0L, null),
        Arguments.of("plugin", 0L, "a".repeat(63)),
        Arguments.of("plugin", 0L, "A".repeat(64)));
  }

  /** 查询原任务允许定义漂移，但插件、配置代次和指纹任一变化都必须拒绝。 */
  @Test
  void comparesPluginConfigurationIndependentlyOfDefinition() {
    CanvasFunctionBinding original =
        new CanvasFunctionBinding(DEFINITION, "plugin", 7, FINGERPRINT);
    CanvasFunctionDefinition changed = CanvasFunctionCatalogTest.function("renamed-preview");
    assertTrue(
        original.samePluginConfiguration(
            new CanvasFunctionBinding(changed, "plugin", 7, FINGERPRINT)));
    assertFalse(
        original.samePluginConfiguration(
            new CanvasFunctionBinding(changed, "another-plugin", 7, FINGERPRINT)));
    assertFalse(
        original.samePluginConfiguration(
            new CanvasFunctionBinding(changed, "plugin", 8, FINGERPRINT)));
    assertFalse(
        original.samePluginConfiguration(
            new CanvasFunctionBinding(changed, "plugin", 7, "b".repeat(64))));
  }
}
