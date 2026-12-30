package fun.fengwk.kkstudio.harness.tool.builtin.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.BoundEnvironment;
import fun.fengwk.kkstudio.harness.tool.TestToolContexts;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** EnvironmentCapabilityTool 的委托、环境绑定缺失防护与构造一致性校验测试。 */
class EnvironmentCapabilityToolTest {

  private static final EnvironmentCapabilityDescriptor FS_READ =
      EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ);
  private static final EnvironmentCapabilityDescriptor PROCESS_EXEC =
      EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC);

  /**
   * 构造时校验 descriptor 的 schema（capability 原始或模型 Schema）与 defaultTimeout 与 capability descriptor 匹配。
   */
  @Test
  void constructorRejectsMismatchedSchemaOrDefaultTimeout() {
    ToolDescriptor validDescriptor =
        new ToolDescriptor(
            "read",
            "read file",
            "read",
            FS_READ.inputSchema(),
            ToolSideEffect.READ_ONLY,
            FS_READ.defaultTimeout());

    EnvironmentCapabilityTool tool = new EnvironmentCapabilityTool(validDescriptor, FS_READ);
    assertEquals(validDescriptor, tool.descriptor());
    assertEquals(FS_READ, tool.capability());
    assertEquals(ToolRequirements.environment(), tool.requirements());

    // Schema mismatch
    ToolDescriptor badSchema =
        new ToolDescriptor(
            "read",
            "read file",
            "read",
            new InputSchema(null, Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            FS_READ.defaultTimeout());
    assertThrows(
        IllegalArgumentException.class, () -> new EnvironmentCapabilityTool(badSchema, FS_READ));

    // defaultTimeout mismatch
    ToolDescriptor badTimeout =
        new ToolDescriptor(
            "read",
            "read file",
            "read",
            FS_READ.inputSchema(),
            ToolSideEffect.READ_ONLY,
            Duration.ofMinutes(99));
    assertThrows(
        IllegalArgumentException.class, () -> new EnvironmentCapabilityTool(badTimeout, FS_READ));
  }

  /** 没有绑定环境时返回明确的未执行错误，而不是抛出异常。 */
  @Test
  void executeWithoutBoundEnvironmentReturnsErrorResult() throws Exception {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "read",
            "read file",
            "read",
            FS_READ.inputSchema(),
            ToolSideEffect.READ_ONLY,
            FS_READ.defaultTimeout());
    EnvironmentCapabilityTool tool = new EnvironmentCapabilityTool(descriptor, FS_READ);

    ToolExecutionRequest request =
        new ToolExecutionRequest(
            descriptor,
            new ToolCall("call-1", "read", "{\"path\":\"/srv/repo/demo.txt\"}"),
            Duration.ZERO,
            TestToolContexts.withoutEnvironment());

    ToolOutcome outcome = tool.execute(request, partial -> {});
    assertTrue(outcome.result().error());
    String message = ((TextResultContent) outcome.result().contents().get(0)).text();
    // Environment capability 与 FileTool 对同一缺失环境使用一致的确定性未执行文案。
    assertEquals(
        "This operation needs an Environment. The tool was not executed. "
            + "Select an Environment for the branch and call read again.",
        message);
  }

  /** 显式 timeout_seconds 严格覆盖 capability 默认超时：更短与更长都必须原样生效，不做 min clamp。 */
  @Test
  void resolveTimeoutUsesExplicitArgumentOrCapabilityDefault() {
    EnvironmentCapabilityTool bash = bashTool();

    assertEquals(Duration.ofSeconds(120), bash.descriptor().defaultTimeout());
    // 缺省：使用 definition（capability）默认值
    assertEquals(
        Duration.ofSeconds(120),
        bash.resolveTimeout(call("bash", "{\"command\":\"true\",\"workdir\":\"/srv/repo\"}")));
    // 显式更短
    assertEquals(
        Duration.ofSeconds(7),
        bash.resolveTimeout(
            call(
                "bash", "{\"command\":\"true\",\"workdir\":\"/srv/repo\",\"timeout_seconds\":7}")));
    // 显式更长（7200 秒）：必须原样返回，而不是被默认值截断
    assertEquals(
        Duration.ofSeconds(7200),
        bash.resolveTimeout(
            call(
                "bash",
                "{\"command\":\"true\",\"workdir\":\"/srv/repo\",\"timeout_seconds\":7200}")));
  }

  /** shell 的 timeout_seconds 上限为 24 小时（86400 秒），超过上限的显式值被拒绝。 */
  @Test
  void shellTimeoutAcceptsMaximumAndRejectsLargerValue() {
    EnvironmentCapabilityTool shell = bashTool();
    assertEquals(
        Duration.ofHours(24),
        shell.resolveTimeout(
            call(
                "shell",
                "{\"command\":\"true\",\"workdir\":\"/srv/repo\",\"timeout_seconds\":86400}")));
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                shell.resolveTimeout(
                    call(
                        "shell",
                        "{\"command\":\"true\",\"workdir\":\"/srv/repo\",\"timeout_seconds\":86401}")));
    assertEquals("timeout_seconds must not exceed 86400", error.getMessage());
  }

  /** 正数约束由 timeout 解析逻辑强制（schema 仅声明 integer）：0 与负数都不是合法覆盖，也不是「无 deadline」。 */
  @Test
  void resolveTimeoutRejectsNonPositiveExplicitValue() {
    EnvironmentCapabilityTool bash = bashTool();

    IllegalArgumentException zero =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                bash.resolveTimeout(
                    call(
                        "bash",
                        "{\"command\":\"true\",\"workdir\":\"/srv/repo\",\"timeout_seconds\":0}")));
    assertTrue(zero.getMessage().contains("must be positive"), zero.getMessage());

    IllegalArgumentException negative =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                bash.resolveTimeout(
                    call(
                        "bash",
                        "{\"command\":\"true\",\"workdir\":\"/srv/repo\",\"timeout_seconds\":-5}")));
    assertTrue(negative.getMessage().contains("must be positive"), negative.getMessage());
  }

  /** 未显式传 timeout_seconds 时返回 capability 默认超时（fs.read 为 1 分钟）。 */
  @Test
  void resolveTimeoutWithoutExplicitArgumentUsesCapabilityDefault() {
    EnvironmentCapabilityTool read =
        new EnvironmentCapabilityTool(
            new ToolDescriptor(
                "read",
                "read file",
                "read",
                FS_READ.inputSchema(),
                ToolSideEffect.READ_ONLY,
                FS_READ.defaultTimeout()),
            FS_READ);

    assertEquals(
        Duration.ofMinutes(1),
        read.resolveTimeout(call("read", "{\"path\":\"/srv/repo/demo.txt\"}")));
  }

  @Test
  void nonShellTimeoutAcceptsLargestWholeSecondRepresentableAsNanoseconds() {
    FileTool grep = new FileTool(FileTool.Operation.GREP, mock(ResourceReadGateway.class));

    assertEquals(
        Duration.ofSeconds(9_223_372_036L),
        grep.resolveTimeout(call("grep", "{\"pattern\":\"TODO\",\"timeout_seconds\":9223372036}")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "1.5", "9223372037", "100000000000000000000"})
  void nonShellTimeoutRejectsInvalidOrUnrepresentableSeconds(String seconds) {
    FileTool grep = new FileTool(FileTool.Operation.GREP, mock(ResourceReadGateway.class));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            grep.resolveTimeout(
                call("grep", "{\"pattern\":\"TODO\",\"timeout_seconds\":" + seconds + "}")));
  }

  /** 以 capability schema 构造 bash Tool，用于验证 arguments 级超时解析。 */
  private static EnvironmentCapabilityTool bashTool() {
    return new EnvironmentCapabilityTool(
        new ToolDescriptor(
            "bash",
            "run command",
            "bash",
            PROCESS_EXEC.inputSchema(),
            ToolSideEffect.NON_IDEMPOTENT,
            PROCESS_EXEC.defaultTimeout()),
        PROCESS_EXEC);
  }

  /** 未归一化的 canonical call；resolveTimeout 期望输入已归一化参数。 */
  private static ToolCall call(String toolName, String argumentsJson) {
    return new ToolCall("call-timeout", toolName, argumentsJson);
  }

  /** 正常执行时委托至 BoundEnvironment 的阻塞 execute 并把终态结果包成无 effects 的 outcome。 */
  @Test
  void executeDelegatesToBoundEnvironment() throws Exception {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "read",
            "read file",
            "read",
            FS_READ.inputSchema(),
            ToolSideEffect.READ_ONLY,
            FS_READ.defaultTimeout());
    EnvironmentCapabilityTool tool = new EnvironmentCapabilityTool(descriptor, FS_READ);

    BoundEnvironment boundEnv = mock(BoundEnvironment.class);
    ToolResult expected =
        new ToolResult("call-2", List.of(new TextResultContent("ok")), false, "{}");
    Consumer<ToolResult> progress = partial -> {};

    ToolExecutionContext context =
        new ToolExecutionContext(
            TestIds.id(25001L),
            TestIds.id(25002L),
            TestIds.id(25003L),
            Instant.now(),
            TurnMediaCapabilities.NONE,
            Optional.of(boundEnv),
            null);

    ToolExecutionRequest request =
        new ToolExecutionRequest(
            descriptor,
            new ToolCall("call-2", "read", "{\"path\":\"/srv/repo/demo.txt\"}"),
            Duration.ZERO,
            context);

    when(boundEnv.execute(eq(FS_READ), eq(request), eq(progress))).thenReturn(expected);

    ToolOutcome outcome = tool.execute(request, progress);
    assertEquals(expected, outcome.result());
    verify(boundEnv).execute(FS_READ, request, progress);
  }

  /** 验证 process.exec（bash）请求在缺少必填 workdir 时在构造期被拒绝。 */
  @Test
  void requestCreationRejectsMissingWorkdirForProcessExec() {
    EnvironmentCapabilityTool bash = bashTool();
    ToolCall callWithoutWorkdir = new ToolCall("call-bash", "bash", "{\"command\":\"true\"}");
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ToolExecutionRequest(
                    bash.descriptor(),
                    callWithoutWorkdir,
                    Duration.ZERO,
                    TestToolContexts.withoutEnvironment()));
    assertTrue(error.getMessage().contains("workdir is required"), error.getMessage());
  }

  /** 验证文件能力请求携带未知字段时在构造期被拒绝。 */
  @Test
  void requestCreationRejectsUnknownFieldsForFileTools() {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "read",
            "read file",
            "read",
            FS_READ.inputSchema(),
            ToolSideEffect.READ_ONLY,
            FS_READ.defaultTimeout());
    ToolCall callWithUnknownField =
        new ToolCall(
            "call-read", "read", "{\"path\":\"/srv/repo/demo.txt\",\"unknownField\":\"value\"}");
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ToolExecutionRequest(
                    descriptor,
                    callWithUnknownField,
                    Duration.ZERO,
                    TestToolContexts.withoutEnvironment()));
    assertTrue(error.getMessage().contains("unknownField is not allowed"), error.getMessage());
  }
}
