package fun.fengwk.kkstudio.harness.runtime.invocation.tool;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;

/** ToolBinding 的 definition/environment 契约与不变式。 */
class ToolBindingTest {

  private static final EnvironmentId ENV_ID =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");

  @Test
  void exposesDefinitionAndEnvironmentComponents() {
    // 反射契约锁定 durable binding 的五个组件。
    assertTrue(ToolBinding.class.isRecord());
    RecordComponent[] components = ToolBinding.class.getRecordComponents();
    assertEquals(
        List.of("definition", "environmentSupport", "environmentId", "environmentName", "workdir"),
        Arrays.stream(components).map(RecordComponent::getName).toList());
    assertEquals(AgentToolDefinition.class, components[0].getType());
    assertEquals(EnvironmentSupport.class, components[1].getType());
    assertEquals(EnvironmentId.class, components[2].getType());
    assertEquals(String.class, components[3].getType());
  }

  /** 测试意图：验证三种 EnvironmentSupport 级别与其允许的环境路由形态均能正确构造。 */
  @Test
  void acceptsValidEnvironmentSupportAndRouteBindingShapes() {
    ToolBinding host =
        new ToolBinding(definition("bash"), EnvironmentSupport.NONE, null, null, null);
    assertEquals("bash", host.descriptor().name());
    assertEquals(EnvironmentSupport.NONE, host.environmentSupport());
    assertNull(host.environmentId());
    assertNull(host.environmentName());

    ToolBinding environment =
        new ToolBinding(definition("fs"), EnvironmentSupport.REQUIRED, ENV_ID, "dev", "/workspace");
    assertEquals("fs", environment.descriptor().name());
    assertEquals(EnvironmentSupport.REQUIRED, environment.environmentSupport());
    assertEquals(ENV_ID, environment.environmentId());
    assertEquals("dev", environment.environmentName());

    ToolBinding optionalWithEnv =
        new ToolBinding(
            definition("custom"), EnvironmentSupport.ROUTED, ENV_ID, "dev", "/workspace");
    assertEquals(EnvironmentSupport.ROUTED, optionalWithEnv.environmentSupport());
    assertEquals(ENV_ID, optionalWithEnv.environmentId());
    assertEquals("dev", optionalWithEnv.environmentName());

    ToolBinding optionalWithoutEnv =
        new ToolBinding(definition("custom"), EnvironmentSupport.ROUTED, null, null, null);
    assertEquals(EnvironmentSupport.ROUTED, optionalWithoutEnv.environmentSupport());
    assertNull(optionalWithoutEnv.environmentId());
    assertNull(optionalWithoutEnv.environmentName());
  }

  /**
   * 测试意图：严格校验 EnvironmentSupport 与环境属性组合不变式： NONE 带环境被拒；REQUIRED 缺 id 或缺 name 被拒；ROUTED id/name
   * 不同步被拒；blank 名称被拒；必要字段非空。
   */
  @Test
  void enforcesEnvironmentSupportInvariants() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolBinding(definition("host"), EnvironmentSupport.NONE, ENV_ID, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolBinding(definition("host"), EnvironmentSupport.NONE, null, "dev", null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolBinding(
                definition("host"), EnvironmentSupport.NONE, ENV_ID, "dev", "/workspace"));

    // REQUIRED 的环境身份必须成对；branch 未选择 Environment 时允许两者同时缺失。
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolBinding(definition("fs"), EnvironmentSupport.REQUIRED, null, "dev", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolBinding(definition("fs"), EnvironmentSupport.REQUIRED, ENV_ID, null, null));
    assertDoesNotThrow(
        () -> new ToolBinding(definition("fs"), EnvironmentSupport.REQUIRED, null, null, null));

    // ROUTED 必须成对出现或成对缺失：只带 id 或只带 name 必须被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolBinding(definition("opt"), EnvironmentSupport.ROUTED, ENV_ID, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolBinding(definition("opt"), EnvironmentSupport.ROUTED, null, "dev", null));

    // environmentName 只能是 null 或非空白字符串
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolBinding(
                definition("fs"), EnvironmentSupport.REQUIRED, ENV_ID, " ", "/workspace"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolBinding(
                definition("opt"), EnvironmentSupport.ROUTED, ENV_ID, "   ", "/workspace"));

    assertThrows(
        NullPointerException.class,
        () -> new ToolBinding(null, EnvironmentSupport.NONE, null, null, null));
    assertThrows(
        NullPointerException.class,
        () -> new ToolBinding(definition("bash"), null, null, null, null));
  }

  private static ToolDescriptor descriptor(String name) {
    return ToolInvocationTestData.descriptor(name);
  }

  private static AgentToolDefinition definition(String name) {
    return new AgentToolDefinition(descriptor(name), ToolVisibility.SELECTABLE);
  }
}
