package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.withRendererKey;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.util.List;

class StoreTestSupportTest {
  @Test
  void rendererChangePreservesExternalBinding() {
    assertEquals(sample("bash", "custom"), withRendererKey(sample("bash", "bash"), "custom"));
  }

  @Test
  void rendererChangePreservesTaskChild() {
    assertEquals(sample("task", "custom"), withRendererKey(sample("task", "task"), "custom"));
  }

  @Test
  void rendererChangePreservesInputReceipt() {
    var receipt = new ToolInputReceipt(TestIds.key(6), 7L, T2);
    var result = new ToolResult("call-1", List.of(new JsonResultContent("{}")), false, "{}");
    var answered = sample("ask_user", "ask_user").requestInput(T1).acceptInput(result, receipt, T2);
    assertEquals(
        sample("ask_user", "custom").requestInput(T1).acceptInput(result, receipt, T2),
        withRendererKey(answered, "custom"));
  }

  private ToolInvocation sample(String name, String renderer) {
    var base = StoreTestSupport.hostBinding().descriptor();
    var definition =
        new AgentToolDefinition(
            new ToolDescriptor(
                name,
                base.description(),
                renderer,
                base.inputSchema(),
                base.sideEffect(),
                base.defaultTimeout()),
            StoreTestSupport.hostBinding().definition().visibility());
    var binding =
        name.equals("bash")
            ? new ToolBinding(
                definition,
                EnvironmentSupport.REQUIRED,
                EnvironmentId.of(8L),
                "env",
                "/project",
                "external")
            : new ToolBinding(definition, EnvironmentSupport.NONE, null, null, null);
    return new ToolInvocation(
        1L,
        2L,
        3L,
        4L,
        0,
        new ToolCall("call-1", name, "{}"),
        binding,
        ToolInvocationStatus.READY,
        0,
        null,
        null,
        null,
        T1,
        T1,
        name.equals("task") ? 5L : null);
  }
}
