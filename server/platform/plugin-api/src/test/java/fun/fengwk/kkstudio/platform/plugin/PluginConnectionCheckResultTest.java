package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 连接检查 SPI 的契约测试：两个维度只有声明的取值，未声明能力的实例默认返回空 Optional。
 *
 * <p>这些断言同时锁定 plugin-api 的类级行覆盖门禁：维度枚举与 {@link PluginInstance#connectionCheck()} 的默认实现都必须被真实执行。
 */
class PluginConnectionCheckResultTest {

  /** 测试意图：两个维度的全部合法取值与契约一致。 */
  @Test
  void dimensionsCarryOnlyTheDeclaredValues() {
    assertEquals(
        Set.of("REACHABLE", "UNREACHABLE", "NOT_CHECKED", "INDETERMINATE"),
        Arrays.stream(PluginConnectionCheckResult.Reachability.values())
            .map(Enum::name)
            .collect(Collectors.toSet()));
    assertEquals(
        Set.of("ACCEPTED", "REJECTED", "UNAVAILABLE", "NOT_CHECKED"),
        Arrays.stream(PluginConnectionCheckResult.Authentication.values())
            .map(Enum::name)
            .collect(Collectors.toSet()));
  }

  /** 测试意图：结果按值相等，且维度只以类型化枚举暴露，没有自由文本。 */
  @Test
  void resultIsAValueWithTypedDimensions() {
    PluginConnectionCheckResult result =
        new PluginConnectionCheckResult(
            PluginConnectionCheckResult.Reachability.REACHABLE,
            PluginConnectionCheckResult.Authentication.ACCEPTED);

    assertEquals(
        new PluginConnectionCheckResult(
            PluginConnectionCheckResult.Reachability.REACHABLE,
            PluginConnectionCheckResult.Authentication.ACCEPTED),
        result);
    assertEquals(PluginConnectionCheckResult.Reachability.REACHABLE, result.reachability());
    assertEquals(PluginConnectionCheckResult.Authentication.ACCEPTED, result.authentication());
  }

  /** 测试意图：任何维度缺失都是编程错误，绝不以默认值伪造结论。 */
  @Test
  void missingDimensionsAreRejected() {
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginConnectionCheckResult(
                null, PluginConnectionCheckResult.Authentication.NOT_CHECKED));
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginConnectionCheckResult(
                PluginConnectionCheckResult.Reachability.NOT_CHECKED, null));
  }

  /** 测试意图：未声明能力的实例默认返回空 Optional，绝不隐含任何检查能力。 */
  @Test
  void instancesDeclareNoConnectionCheckByDefault() {
    PluginInstance instance =
        new PluginInstance() {

          @Override
          public void close() {}
        };

    assertEquals(Optional.empty(), instance.connectionCheck());
  }
}
