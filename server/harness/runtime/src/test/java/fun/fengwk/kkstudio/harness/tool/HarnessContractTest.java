package fun.fengwk.kkstudio.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** Tool 契约、执行请求与上下文测试。 */
class HarnessContractTest {

  private static final InputSchema SCHEMA =
      new InputSchema(
          "Test schema",
          Map.of(
              "path", new StringSchema(null),
              "offset", new IntegerSchema(null)),
          Set.of("path"),
          false);
  private static final ToolDescriptor DESCRIPTOR =
      new ToolDescriptor(
          "test_tool",
          "A test tool",
          "test_tool",
          SCHEMA,
          ToolSideEffect.READ_ONLY,
          Duration.ofSeconds(30));

  /**
   * 验证 ToolRequirements 的环境关系声明。
   *
   * <p>环境关系只有执行位置语义：{@code NONE} 工具不参与环境绑定，{@code ROUTED} 文件工具按每次调用的参数决定位置，{@code REQUIRED}
   * 工具只能在绑定环境执行。
   */
  @Test
  void toolRequirementsDeclareEnvironmentSupport() {
    ToolRequirements none = ToolRequirements.none();
    assertEquals(EnvironmentSupport.NONE, none.environmentSupport());

    ToolRequirements routed = ToolRequirements.routed();
    assertEquals(EnvironmentSupport.ROUTED, routed.environmentSupport());

    ToolRequirements env = ToolRequirements.environment();
    assertEquals(EnvironmentSupport.REQUIRED, env.environmentSupport());

    assertThrows(NullPointerException.class, () -> new ToolRequirements(null));
  }

  /** 验证 ToolOutcome 只携带模型可见结果，error 结果同样合法。 */
  @Test
  void toolOutcomeCarriesResultOnly() {
    ToolResult successResult =
        new ToolResult("call-1", List.of(new TextResultContent("done")), false, "{}");
    ToolResult errorResult = ToolResult.error("call-1", "failed");

    ToolOutcome outcome = new ToolOutcome(successResult);
    assertEquals(successResult, outcome.result());

    ToolOutcome validError = new ToolOutcome(errorResult);
    assertTrue(validError.result().error());

    assertThrows(NullPointerException.class, () -> new ToolOutcome(null));
  }

  /** 验证 ToolExecutionContext 的会话/执行根/assistant 入口/冻结能力快照与完整非空校验。 */
  @Test
  void toolExecutionContextValidatesNonNull() {
    Long invocationId = TestIds.id(25001L);
    Long threadId = TestIds.id(25002L);
    Long rootSessionId = TestIds.id(25003L);
    Instant now = Instant.now();
    TurnMediaCapabilities capabilities = TurnMediaCapabilities.NONE;
    BoundEnvironment env = new DummyBoundEnvironment();

    ToolExecutionContext ctxWithEnv =
        new ToolExecutionContext(
            invocationId, threadId, rootSessionId, now, capabilities, Optional.of(env), null);
    assertEquals(invocationId, ctxWithEnv.invocationId());
    assertEquals(threadId, ctxWithEnv.threadId());
    assertEquals(rootSessionId, ctxWithEnv.rootSessionId());
    assertEquals(now, ctxWithEnv.executedAt());
    assertEquals(capabilities, ctxWithEnv.mediaCapabilities());
    assertEquals(env, ctxWithEnv.environment().orElseThrow());

    ToolExecutionContext ctxWithoutEnv =
        new ToolExecutionContext(
            invocationId, threadId, rootSessionId, now, capabilities, Optional.empty(), null);
    assertFalse(ctxWithoutEnv.environment().isPresent());

    // 完整非空校验
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolExecutionContext(
                null, threadId, rootSessionId, now, capabilities, Optional.empty(), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolExecutionContext(
                invocationId, null, rootSessionId, now, capabilities, Optional.empty(), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolExecutionContext(
                invocationId, threadId, null, now, capabilities, Optional.empty(), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolExecutionContext(
                invocationId, threadId, rootSessionId, null, capabilities, Optional.empty(), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolExecutionContext(
                invocationId, threadId, rootSessionId, now, null, Optional.empty(), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolExecutionContext(
                invocationId,
                threadId,
                rootSessionId,
                now,
                capabilities,
                (Optional<BoundEnvironment>) null,
                null));
  }

  /** 验证 BoundEnvironment 执行窄能力契约。 */
  @Test
  void boundEnvironmentContract() {
    DummyBoundEnvironment env = new DummyBoundEnvironment();

    EnvironmentCapabilityDescriptor cap =
        new EnvironmentCapabilityDescriptor(
            new EnvironmentCapabilityId("fs.read"), SCHEMA, Duration.ofSeconds(10));
    ToolExecutionRequest req =
        new ToolExecutionRequest(
            DESCRIPTOR,
            new ToolCall("call-1", "test_tool", "{\"path\":\"a.txt\"}"),
            Duration.ZERO,
            TestToolContexts.withoutEnvironment());
    ToolResult result = env.execute(cap, req, partial -> {});
    assertEquals("call-1", result.toolCallId());
  }

  /**
   * 验证 ToolExecutionRequest 原样保存调用与已解析的 timeout，不做二次回落。
   *
   * <p>默认 Tool 的 {@link Tool#resolveTimeout} 只返回 descriptor.defaultTimeout()，因此 0 与显式值都按原样进入请求。
   */
  @Test
  void toolExecutionRequestKeepsTheCallAndResolvedTimeout() {
    ToolCall call = new ToolCall("call-1", "test_tool", "{\"offset\":20,\"path\":\"README.md\"}");
    ToolExecutionContext context = TestToolContexts.withoutEnvironment();
    ToolExecutionRequest request =
        new ToolExecutionRequest(DESCRIPTOR, call, Duration.ZERO, context);

    assertEquals(call, request.call());
    assertEquals(context, request.context());
    // timeout 是执行前解析完成的唯一结果：请求原样保存，0 表示没有 deadline。
    assertEquals(Duration.ZERO, request.timeout());
    assertEquals(
        Duration.ofSeconds(5),
        new ToolExecutionRequest(DESCRIPTOR, call, Duration.ofSeconds(5), context).timeout());

    // 默认 resolveTimeout 只返回 definition 默认值，不读取 arguments。
    Tool defaultTimeoutTool = tool(DESCRIPTOR, ToolRequirements.none());
    assertEquals(Duration.ofSeconds(30), defaultTimeoutTool.resolveTimeout(call));

    // 拒绝负数超时
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolExecutionRequest(DESCRIPTOR, call, Duration.ofSeconds(-1), context));
    assertThrows(
        NullPointerException.class,
        () -> new ToolExecutionRequest(DESCRIPTOR, call, Duration.ZERO, null));
  }

  /** 构造仅覆盖 descriptor/requirements 的匿名 Tool，用于验证默认 SPI 行为。 */
  private static Tool tool(ToolDescriptor descriptor, ToolRequirements requirements) {
    return new Tool() {
      @Override
      public ToolDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public ToolRequirements requirements() {
        return requirements;
      }

      @Override
      public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress) {
        return dummyOutcome();
      }
    };
  }

  /** ToolContribution 只保存定义与可执行工具，非空组件校验。 */
  @Test
  void toolContributionStoresDefinitionAndTool() {
    AgentToolDefinition definition = new AgentToolDefinition(DESCRIPTOR, ToolVisibility.SELECTABLE);
    Tool tool =
        new Tool() {
          @Override
          public ToolDescriptor descriptor() {
            return DESCRIPTOR;
          }

          @Override
          public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress) {
            return dummyOutcome();
          }
        };

    ToolContribution contribution = new ToolContribution(definition, tool);
    assertEquals(definition, contribution.definition());
    assertEquals(tool, contribution.tool());

    ToolContribution viaFactory = ToolContribution.of(tool, ToolVisibility.INTERNAL);
    assertEquals(
        new AgentToolDefinition(DESCRIPTOR, ToolVisibility.INTERNAL), viaFactory.definition());
    assertEquals(tool, viaFactory.tool());

    assertThrows(NullPointerException.class, () -> new ToolContribution(null, tool));
    assertThrows(NullPointerException.class, () -> new ToolContribution(definition, null));
    assertThrows(
        NullPointerException.class, () -> ToolContribution.of(null, ToolVisibility.INTERNAL));
  }

  private static ToolOutcome dummyOutcome() {
    return new ToolOutcome(
        new ToolResult("call-1", List.of(new TextResultContent("ok")), false, "{}"));
  }

  private static final class DummyBoundEnvironment implements BoundEnvironment {
    @Override
    public ToolResult execute(
        EnvironmentCapabilityDescriptor capability,
        ToolExecutionRequest request,
        Consumer<ToolResult> progress) {
      return dummyOutcome().result();
    }
  }
}
