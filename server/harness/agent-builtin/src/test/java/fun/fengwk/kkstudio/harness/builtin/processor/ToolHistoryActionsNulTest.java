package fun.fengwk.kkstudio.harness.builtin.processor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.ToolHistoryRenderRequest;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 渲染出的历史动作带入参数里的 NUL 时，冻结后的响应仍须通过响应校验。 */
class ToolHistoryActionsNulTest {

  @Test
  void renderedHistoryActionReplacesNulSoFrozenResponseRemainsValid() {
    FileTool grep =
        new FileTool(
            "grep",
            FileTool.Operation.GREP,
            "grep.md",
            EnvironmentCapabilityIds.FS_GREP,
            ToolSideEffect.READ_ONLY,
            (request, progress) -> null);
    ToolBinding binding =
        new ToolBinding(
            new AgentToolDefinition(grep.descriptor(), ToolVisibility.SELECTABLE),
            new ContributorBinding("builtin", "environment.grep"),
            EnvironmentSupport.REQUIRED,
            EnvironmentId.of(UUID.randomUUID()),
            "env",
            "/work");
    String arguments = "{\"pattern\":\"a\\" + "u0000b\",\"path\":\"/work\"}";
    ProviderResponse response =
        new ProviderResponse(
            "",
            "",
            List.of(new ProviderToolCall("c1", "grep", arguments)),
            GenerationStopReason.COMPLETE,
            new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
            "req",
            null);
    assertDoesNotThrow(() -> ModelResponseValidator.validate(response));

    ProviderResponse frozen =
        ToolHistoryActions.freeze(
            response,
            List.of(binding),
            (candidate, call) ->
                grep.historyRenderer()
                    .orElseThrow()
                    .render(new ToolHistoryRenderRequest(call, "env")));

    assertDoesNotThrow(() -> ModelResponseValidator.validate(frozen));
    // durable 参数逐字保留，只有派生展示文本去掉 NUL。
    assertEquals(arguments.length(), frozen.toolCalls().getFirst().argumentsJson().length());
    assertEquals(
        "search for a\uFFFDb in /work in environment env",
        frozen.toolCalls().getFirst().historyAction());
  }
}
