package fun.fengwk.kkstudio.platform.harness.tool.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** pi-base docs/tools/read.zh-CN.md：路径解析必须先于权限判断。 */
class CanonicalPathPermissionTest {
  @ParameterizedTest
  @CsvSource({
    "/repo/src,../secret,repo/secret",
    "/repo/src,../secret/,repo/secret/",
    "/repo/src,a/../../secret,repo/secret",
    "C:/repo/src,..\\secret,C:/repo/secret",
    "C:/repo/src,a\\..\\..\\secret,C:/repo/secret",
    "//host/share/src,..\\secret,//host/share/secret"
  })
  void traversalCannotBypassDenyAndRetriesUseFrozenBinding(String cwd, String path, String denied) {
    InputSchema schema =
        new InputSchema(
            "arguments", Map.of("path", new StringSchema("path")), Set.of("path"), false);
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "read",
            "read",
            "read",
            ToolArgumentCanonicalizer.modelSchema("read", schema),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(10));
    ToolBinding binding =
        new ToolBinding(
            new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
            new ContributorBinding("builtin", "read"),
            EnvironmentSupport.ROUTED,
            EnvironmentId.parse("11111111-1111-1111-1111-111111111111"),
            "dev",
            cwd);
    ToolCall raw =
        new ToolCall("call", "read", "{\"path\":\"" + path.replace("\\", "\\\\") + "\"}");
    ToolInvocationRequest preflight = new ToolInvocationRequest(raw, binding);
    ToolInvocationRequest retry = new ToolInvocationRequest(raw, binding);
    assertEquals(preflight.call(), retry.call());
    ToolSettings settings =
        new ToolSettings(
            Map.of(
                "*",
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule(denied, PermissionAction.DENY))));
    PermissionEvaluator evaluator = new PermissionEvaluator(new BashSurfaceAnalyzer());
    assertEquals(
        PermissionAction.DENY,
        evaluator.evaluate(
            new PermissionEvaluationContext("read", preflight.call().argumentsJson(), settings)));
    assertEquals(path, JsonValues.readTree(raw.argumentsJson()).path("path").asText());
  }
}
