package fun.fengwk.kkstudio.harness.builtin.runtime.history;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultReason;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallDiagnostic;
import fun.fengwk.kkstudio.harness.model.provider.codec.ProviderToolCallDiagnosticJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.history.ToolResultModelContents;
import fun.fengwk.kkstudio.harness.spi.driver.HistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** HistoryPayloadMapper 纯映射测试：ASSISTANT / ASSISTANT_ERROR / TOOL / synthetic 四种 payload 的精确结构。 */
class HistoryPayloadMapperTest {

  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final BuiltinHistoryPayloadMapper BUILTIN_MAPPER =
      new BuiltinHistoryPayloadMapper();
  private static final HistoryPayloadMapper MAPPER = new HistoryPayloadMapper();

  @Test
  void assistantPayloadOrdersThinkingTextThenToolCalls() {
    ProviderResponse response =
        new ProviderResponse(
            "final text",
            "thinking here",
            List.of(
                new ProviderToolCall("call-1", "bash", "{}"),
                new ProviderToolCall("call-2", "grep", "{}")),
            GenerationStopReason.COMPLETE,
            usage(),
            "req",
            null);
    MessagePayload payload =
        BUILTIN_MAPPER.assistantPayload(
            response,
            List.of(
                binding(),
                new ToolBinding(definition("grep"), EnvironmentSupport.NONE, null, null, null)),
            null,
            null,
            null);
    assertEquals(4, payload.message().contents().size());
    assertEquals(
        "thinking here", ((ThinkingMessageContent) payload.message().contents().get(0)).text());
    assertEquals("final text", ((TextMessageContent) payload.message().contents().get(1)).text());
    assertEquals(
        "call-1", ((ToolCallMessageContent) payload.message().contents().get(2)).toolCallId());
    assertEquals(
        "call-2", ((ToolCallMessageContent) payload.message().contents().get(3)).toolCallId());
    assertEquals("bash", ((ToolCallMessageContent) payload.message().contents().get(2)).toolName());
    AssistantMessageMetadata metadata = payload.assistantMetadata();
    assertEquals(GenerationStopReason.COMPLETE, metadata.stopReason());
    assertEquals(usage(), metadata.usage());
    assertNull(payload.toolResultMetadata());
  }

  /** 成功 metadata 必须冻结实际执行 ModelSelection、请求开始时间与 Provider 报告的 service tier。 */
  @Test
  void assistantPayloadFreezesActualModelRequestedAtAndServiceTier() {
    ProviderResponse response =
        new ProviderResponse(
            "text", "", List.of(), GenerationStopReason.COMPLETE, usage(), "req", "priority");
    ModelSelection model = new ModelSelection(id(211), "default");
    Instant requestedAt = NOW.minusSeconds(1);

    AssistantMessageMetadata metadata =
        BUILTIN_MAPPER
            .assistantPayload(response, List.of(), model, requestedAt, null)
            .assistantMetadata();

    assertEquals(model, metadata.model());
    assertEquals(requestedAt, metadata.requestedAt());
    assertEquals("priority", metadata.responseServiceTier());
  }

  @Test
  void assistantPayloadIncludesToolCallDiagnosticsAsJsonWarnings() {
    ProviderToolCallDiagnostic diagnostic =
        new ProviderToolCallDiagnostic(
            0, "call-bad", "bash", "{\"unclosed\":", "syntax error in arguments");
    ProviderResponse response =
        new ProviderResponse(
            "part 1",
            "",
            List.of(),
            GenerationStopReason.COMPLETE,
            usage(),
            "req",
            null,
            List.of(diagnostic));

    MessagePayload payload = BUILTIN_MAPPER.assistantPayload(response, List.of(), null, null, null);
    assertEquals(2, payload.message().contents().size());
    assertEquals("part 1", ((TextMessageContent) payload.message().contents().get(0)).text());
    JsonMessageContent jsonContent = (JsonMessageContent) payload.message().contents().get(1);
    assertEquals(new ProviderToolCallDiagnosticJsonCodec().encode(diagnostic), jsonContent.json());
  }

  /** 意图：验证 complete calls 与 diagnostics 按原始 call index 顺序交错投影，而不是把 diagnostics 全部移到末尾。 */
  @Test
  void assistantPayloadPreservesInterleavedOutcomeOrderOfCallsAndDiagnostics() {
    ProviderToolCall call1 = new ProviderToolCall("call-1", "bash", "{}");
    ProviderToolCall call3 = new ProviderToolCall("call-3", "read", "{}");
    ProviderToolCallDiagnostic diag2 =
        new ProviderToolCallDiagnostic(1, "call-2", "grep", "{", "truncated");

    ProviderResponse response =
        new ProviderResponse(
            "result",
            "",
            List.of(call1, call3),
            GenerationStopReason.LENGTH,
            usage(),
            "req",
            null,
            List.of(diag2));

    MessagePayload payload =
        BUILTIN_MAPPER.assistantPayload(response, List.of(binding()), null, null, null);
    assertEquals(4, payload.message().contents().size());
    assertEquals("result", ((TextMessageContent) payload.message().contents().get(0)).text());
    assertEquals(
        "call-1", ((ToolCallMessageContent) payload.message().contents().get(1)).toolCallId());
    assertTrue(payload.message().contents().get(2) instanceof JsonMessageContent);
    assertEquals(
        new ProviderToolCallDiagnosticJsonCodec().encode(diag2),
        ((JsonMessageContent) payload.message().contents().get(2)).json());
    assertEquals(
        "call-3", ((ToolCallMessageContent) payload.message().contents().get(3)).toolCallId());
  }

  @Test
  void assistantPayloadWithOnlyThinkingOrEmptyContentFallsBackToEmptyText() {
    MessagePayload thinkingOnly =
        BUILTIN_MAPPER.assistantPayload(
            new ProviderResponse(
                "", "thinking", List.of(), GenerationStopReason.COMPLETE, usage(), null, null),
            List.of(),
            null,
            null,
            null);
    assertEquals(1, thinkingOnly.message().contents().size());
    assertTrue(thinkingOnly.message().contents().get(0) instanceof ThinkingMessageContent);

    MessagePayload empty =
        BUILTIN_MAPPER.assistantPayload(
            new ProviderResponse(
                "", "", List.of(), GenerationStopReason.COMPLETE, usage(), null, null),
            List.of(),
            null,
            null,
            null);
    assertEquals(1, empty.message().contents().size());
    assertEquals("", ((TextMessageContent) empty.message().contents().get(0)).text());
  }

  @Test
  void assistantPayloadFreezesRendererKeyFromTheModelToolBinding() {
    ProviderResponse response =
        new ProviderResponse(
            "",
            "",
            List.of(new ProviderToolCall("call-1", "bash", "{}")),
            GenerationStopReason.COMPLETE,
            usage(),
            null,
            null);

    MessagePayload payload =
        BUILTIN_MAPPER.assistantPayload(response, List.of(binding()), null, null, null);
    ToolCallMessageContent call = (ToolCallMessageContent) payload.message().contents().get(0);
    assertEquals("shell-command", call.rendererKey());
    // 无匹配 binding（unknown tool 槽位）时 renderer fallback 固定为 "tool"。
    MessagePayload unbound =
        BUILTIN_MAPPER.assistantPayload(
            response,
            List.of(new ToolBinding(definition("grep"), EnvironmentSupport.NONE, null, null, null)),
            null,
            null,
            null);
    ToolCallMessageContent unboundCall =
        (ToolCallMessageContent) unbound.message().contents().get(0);
    assertEquals(HistoryPayloadMapper.UNBOUND_RENDERER_KEY, unboundCall.rendererKey());
  }

  /** 成功响应冻结的历史动作按原样持久化；未冻结 action 时保持 null，arguments 不丢失。 */
  @Test
  void assistantPayloadFreezesHistoryAction() {
    ProviderResponse response =
        new ProviderResponse(
            "",
            "",
            List.of(
                new ProviderToolCall("call-1", "fs_read", "{\"path\":\"a.txt\"}", "read a.txt"),
                new ProviderToolCall("call-2", "fs_read", "{\"path\":\"b.txt\"}")),
            GenerationStopReason.COMPLETE,
            usage(),
            null,
            null);
    ToolBinding environmentBinding =
        new ToolBinding(
            definition("fs_read"),
            EnvironmentSupport.REQUIRED,
            new EnvironmentId(id(1)),
            "dev",
            (new EnvironmentId(id(1))) == null ? null : "/workspace");

    MessagePayload payload =
        BUILTIN_MAPPER.assistantPayload(response, List.of(environmentBinding), null, null, null);

    ToolCallMessageContent frozen = (ToolCallMessageContent) payload.message().contents().get(0);
    assertEquals("read a.txt", frozen.historyAction());
    assertEquals("{\"path\":\"a.txt\"}", frozen.argumentsJson());
    ToolCallMessageContent unfrozen = (ToolCallMessageContent) payload.message().contents().get(1);
    assertNull(unfrozen.historyAction());
    assertEquals("{\"path\":\"b.txt\"}", unfrozen.argumentsJson());
  }

  @Test
  void assistantErrorPayloadUsesKindNameAndMessage() {
    AssistantErrorPayload payload =
        BUILTIN_MAPPER.assistantErrorPayload(
            new ModelInvocationError(ProviderErrorKind.AUTHENTICATION, "token expired"), null);
    assertEquals("AUTHENTICATION", payload.error().code());
    assertEquals("token expired", payload.error().message());
  }

  /** HTTP 错误正文含超长 / 换行 / 首尾空白时，原样映射为 AssistantError。 */
  @Test
  void assistantErrorPayloadPreservesFullUpstreamErrorBody() {
    String body = "\n<html>\n  <body>" + "x".repeat(2049) + "</body>\n</html>\n";
    AssistantErrorPayload payload =
        BUILTIN_MAPPER.assistantErrorPayload(
            new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, body), null);
    assertEquals("INVALID_REQUEST", payload.error().code());
    assertEquals(body, payload.error().message());
  }

  @Test
  void toolResultPayloadSucceededMapsTextAndJsonContents() {
    ToolInvocation invocation =
        succeededInvocation(
            new ToolResult(
                "call-1",
                List.of(new TextResultContent("plain"), new JsonResultContent("{\"a\":1}")),
                false,
                "{}"));
    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);
    assertFalse(result.error());
    assertEquals("shell-command", result.rendererKey());
    assertEquals("{}", result.detailsJson());
    assertEquals(2, result.contents().size());
    assertEquals("plain", ((TextMessageContent) result.contents().get(0)).text());
    assertEquals("{\"a\":1}", ((JsonMessageContent) result.contents().get(1)).json());
    ToolResultMetadata metadata = payload.toolResultMetadata();
    assertEquals(ToolResultStatus.SUCCEEDED, metadata.status());
    assertEquals(id(7L), metadata.assistantEntryId());
    assertEquals(3, metadata.callIndex());
    assertEquals("call-1", result.toolCallId());
    assertFalse(metadata.synthetic());
    assertNull(metadata.reason());
  }

  @Test
  void toolResultPayloadForEditKeepsPersistedContentsShortAndDetailsUnchanged() {
    String sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    String diff = "@@ -1 +1 @@\n-old\n+new";
    String detailsJson =
        "{\"editReview\":{\"path\":\"src/Main.java\",\"diff\":\""
            + diff.replace("\n", "\\n")
            + "\",\"sha256\":\""
            + sha256
            + "\"}}";
    String shortText = "Edited successfully. Replacements: 1";

    ToolInvocation invocation =
        succeededInvocation(
            new ToolResult(
                "call-1", List.of(new TextResultContent(shortText)), false, detailsJson));

    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);

    assertEquals(1, result.contents().size());
    assertEquals(shortText, ((TextMessageContent) result.contents().get(0)).text());
    assertFalse(((TextMessageContent) result.contents().get(0)).text().contains("Diff:"));
    assertEquals(detailsJson, result.detailsJson());
  }

  @Test
  void toolResultPayloadSucceededMapsStableSessionResource() {
    UUID fileToken = key(1);
    ResourceRef resource =
        new ResourceRef(
            ResourceRef.sessionResourceUri(fileToken),
            "text/plain",
            "report.txt",
            3L,
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    ToolInvocation invocation =
        succeededInvocation(
            new ToolResult(
                "call-1",
                List.of(new ResourceResultContent(resource, "complete preview")),
                false,
                "{}"));
    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().getFirst();
    ResourceMessageContent mapped = (ResourceMessageContent) result.contents().getFirst();
    assertEquals(fileToken, mapped.fileToken());
    assertEquals("report.txt", mapped.name());
    assertEquals("complete preview", mapped.preview());
  }

  @Test
  void toolResultPayloadRejectsTransientUploadResource() {
    ResourceRef resource =
        new ResourceRef(
            ResourceRef.blobUploadUri(id(2)),
            "text/plain",
            "report.txt",
            3L,
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    ToolResult result =
        new ToolResult(
            "call-1",
            List.of(new ResourceResultContent(resource, "complete preview")),
            false,
            "{}");
    assertThrows(IllegalArgumentException.class, () -> succeededInvocation(result));
  }

  @Test
  void toolResultPayloadSucceededWithUnmappableContentFallsBackToEmptyText() {
    ToolInvocation invocation =
        succeededInvocation(
            new ToolResult("call-1", List.of(new TextResultContent("")), false, "{}"));
    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);
    assertEquals(1, result.contents().size());
    assertEquals("", ((TextMessageContent) result.contents().get(0)).text());
  }

  @Test
  void toolResultPayloadNonSuccessUsesErrorMessageAndCodecDetails() {
    for (ToolInvocationStatus status :
        List.of(
            ToolInvocationStatus.FAILED,
            ToolInvocationStatus.CANCELLED,
            ToolInvocationStatus.UNKNOWN)) {
      ToolInvocation invocation =
          terminalInvocation(status, new ToolInvocationError("KIND_X", "boom"));
      MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
      ToolResultMessageContent result =
          (ToolResultMessageContent) payload.message().contents().get(0);
      assertTrue(result.error());
      assertEquals("boom", ((TextMessageContent) result.contents().get(0)).text());
      ToolInvocationError decoded =
          StrictJson.standard().read(result.detailsJson(), ToolInvocationError.class, "error");
      assertEquals("KIND_X", decoded.kind());
      assertEquals("boom", decoded.message());
      assertEquals(invocation.call().toolName(), result.toolName());
      assertEquals(
          switch (status) {
            case FAILED -> ToolResultStatus.FAILED;
            case CANCELLED -> ToolResultStatus.CANCELLED;
            case UNKNOWN -> ToolResultStatus.UNKNOWN;
            default -> throw new IllegalStateException();
          },
          payload.toolResultMetadata().status());
    }
  }

  @Test
  void toolResultPayloadSucceededWithEmptyContentsFallsBackToEmptyText() {
    ToolInvocation invocation =
        succeededInvocation(new ToolResult("call-1", List.of(), false, "{}"));
    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);
    assertEquals(1, result.contents().size());
    assertEquals("", ((TextMessageContent) result.contents().get(0)).text());
  }

  @Test
  void toolResultPayloadSucceededPreservesResultErrorFlag() {
    ToolInvocation invocation =
        succeededInvocation(
            new ToolResult("call-1", List.of(new TextResultContent("boom")), true, "{}"));
    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);
    assertTrue(result.error());
    assertEquals("{}", result.detailsJson());
  }

  @Test
  void toolResultPayloadRejectsNonTerminalInvocation() {
    ToolInvocation ready =
        new ToolInvocation(
            id(1L),
            id(2L),
            id(3L),
            id(7L),
            0,
            call(),
            binding(),
            ToolInvocationStatus.READY,
            0,
            null,
            null,
            null,
            NOW,
            NOW,
            null);
    assertThrows(
        IllegalArgumentException.class,
        () -> MAPPER.toolResultPayload(ready, ImageInputTier.P1080));
  }

  @Test
  void syntheticHistoryCutToolResultIsStableUnknownWithNoResultProvided() {
    MessagePayload payload =
        MAPPER.syntheticHistoryCutToolResult(
            id(7L), 2, new ToolCallMessageContent("call-9", "bash", "shell-command", "{}"));
    ToolResultMetadata metadata = payload.toolResultMetadata();
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);
    assertEquals("call-9", result.toolCallId());
    assertEquals(id(7L), metadata.assistantEntryId());
    assertEquals(2, metadata.callIndex());
    assertEquals(ToolResultStatus.UNKNOWN, metadata.status());
    assertTrue(metadata.synthetic());
    assertEquals(ToolResultReason.HISTORY_CUT, metadata.reason());
    assertTrue(result.error());
    assertEquals("No result provided", ((TextMessageContent) result.contents().get(0)).text());
    assertEquals("{}", result.detailsJson());
  }

  /** unknown tool 的 immediate FAILED 槽位 binding 为空：durable renderer fallback 固定为 {@code tool}。 */
  @Test
  void failedToolResultWithoutBindingFallsBackToToolRendererKey() {
    ToolInvocation invocation =
        new ToolInvocation(
            id(1L),
            id(2L),
            id(3L),
            id(7L),
            3,
            new ToolCall("call-1", "undeclared", "{}"),
            null,
            ToolInvocationStatus.FAILED,
            0,
            ToolApproval.notRequired(),
            null,
            new ToolInvocationError("UNKNOWN_TOOL", "unknown tool: undeclared"),
            NOW,
            NOW,
            null);
    MessagePayload payload = MAPPER.toolResultPayload(invocation, ImageInputTier.P1080);
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().get(0);
    assertEquals("tool", result.rendererKey());
    assertTrue(result.error());
    assertEquals(
        "unknown tool: undeclared", ((TextMessageContent) result.contents().get(0)).text());
  }

  /** 已接受回答的结果：Invocation 行在物化后被物理删除，因此 durable 回执必须随结果迁入 Entry 元数据。 */
  @Test
  void answeredToolResultMigratesItsReceiptIntoMetadata() {
    ToolInputReceipt receipt =
        new ToolInputReceipt(key(21), id(91), Instant.parse("2026-09-27T00:00:00Z"));
    ToolInvocation answered =
        new ToolInvocation(
            id(1L),
            id(2L),
            id(3L),
            id(7L),
            0,
            call(),
            binding(),
            ToolInvocationStatus.SUCCEEDED,
            0,
            null,
            new ToolResult("call-1", List.of(new TextResultContent("ok")), false, "{}"),
            null,
            NOW,
            NOW,
            receipt,
            null);

    MessagePayload payload = MAPPER.toolResultPayload(answered, ImageInputTier.P1080);

    assertEquals(receipt, payload.toolResultMetadata().inputReceipt());
    assertEquals(ToolResultStatus.SUCCEEDED, payload.toolResultMetadata().status());
    // 回执不进入业务 details：detailsJson 仍是结果自身的载荷。
    assertEquals(
        "{}", ((ToolResultMessageContent) payload.message().contents().get(0)).detailsJson());
    // 普通执行成功与 synthetic 结果都不携带回执。
    assertNull(
        MAPPER
            .toolResultPayload(
                succeededInvocation(new ToolResult("call-1", List.of(), false, "{}")),
                ImageInputTier.P1080)
            .toolResultMetadata()
            .inputReceipt());
    assertNull(
        MAPPER
            .syntheticHistoryCutToolResult(
                id(7L), 0, new ToolCallMessageContent("call-1", "bash", "bash", "{}"))
            .toolResultMetadata()
            .inputReceipt());
  }

  @Test
  void modelDiffFollowsFrozenBindingToolNameAndIgnoresRendererKeyOrPluginForgery() {
    String details =
        "{\"editReview\":{\"path\":\"src/Main.java\",\"diff\":\"+new\",\"sha256\":null}}";
    ToolResult successResult =
        new ToolResult("call-edit", List.of(new TextResultContent("Edited.")), false, details);

    // 可信 edit 绑定但展示键改成自定义值：模型仍看到权威 diff。
    ToolBinding customRendererEdit =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "edit",
                    "desc",
                    "custom-edit-card",
                    new InputSchema("arguments", Map.of(), Set.of(), false),
                    ToolSideEffect.NON_IDEMPOTENT,
                    Duration.ofSeconds(30)),
                ToolVisibility.SELECTABLE),
            EnvironmentSupport.REQUIRED,
            EnvironmentId.of(id(50L)),
            "env",
            "/repo");
    ToolInvocation editInvocation =
        new ToolInvocation(
            id(1L),
            id(2L),
            id(3L),
            id(7L),
            0,
            new ToolCall("call-edit", "edit", "{}"),
            customRendererEdit,
            ToolInvocationStatus.SUCCEEDED,
            1,
            ToolApproval.notRequired(),
            successResult,
            null,
            NOW,
            NOW,
            null);
    ToolResultMessageContent editContent =
        (ToolResultMessageContent)
            MAPPER
                .toolResultPayload(editInvocation, ImageInputTier.P1080)
                .message()
                .contents()
                .get(0);
    assertEquals("custom-edit-card", editContent.rendererKey());
    assertEquals(2, ToolResultModelContents.contentsOf(editContent).size());

    // 插件把自己的展示键伪装成 edit 并伪造 details.editReview：模型内容不附加 diff。
    ToolBinding pluginBinding =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "plugin-edit",
                    "desc",
                    "edit",
                    new InputSchema("arguments", Map.of(), Set.of(), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(30)),
                ToolVisibility.SELECTABLE),
            EnvironmentSupport.NONE,
            null,
            null,
            null);
    ToolInvocation pluginInvocation =
        new ToolInvocation(
            id(11L),
            id(2L),
            id(3L),
            id(7L),
            0,
            new ToolCall("call-edit", "plugin-edit", "{}"),
            pluginBinding,
            ToolInvocationStatus.SUCCEEDED,
            1,
            ToolApproval.notRequired(),
            successResult,
            null,
            NOW,
            NOW,
            null);
    ToolResultMessageContent pluginContent =
        (ToolResultMessageContent)
            MAPPER
                .toolResultPayload(pluginInvocation, ImageInputTier.P1080)
                .message()
                .contents()
                .get(0);
    assertEquals("edit", pluginContent.rendererKey());
    assertEquals(pluginContent.contents(), ToolResultModelContents.contentsOf(pluginContent));
  }

  private static ToolInvocation succeededInvocation(ToolResult result) {
    return new ToolInvocation(
        id(1L),
        id(2L),
        id(3L),
        id(7L),
        3,
        call(),
        binding(),
        ToolInvocationStatus.SUCCEEDED,
        1,
        ToolApproval.notRequired(),
        result,
        null,
        NOW,
        NOW,
        null);
  }

  private static ToolInvocation terminalInvocation(
      ToolInvocationStatus status, ToolInvocationError error) {
    return new ToolInvocation(
        id(1L),
        id(2L),
        id(3L),
        id(7L),
        3,
        call(),
        binding(),
        status,
        status == ToolInvocationStatus.UNKNOWN ? 1 : 0,
        ToolApproval.notRequired(),
        null,
        error,
        NOW,
        NOW,
        null);
  }

  private static ToolCall call() {
    return new ToolCall("call-1", "bash", "{}");
  }

  private static ToolBinding binding() {
    return new ToolBinding(definition("bash"), EnvironmentSupport.NONE, null, null, null);
  }

  private static AgentToolDefinition definition(String name) {
    return new AgentToolDefinition(descriptor(name), ToolVisibility.SELECTABLE);
  }

  private static ToolDescriptor descriptor(String name) {
    return new ToolDescriptor(
        name,
        "desc",
        name.equals("bash") ? "shell-command" : name,
        new InputSchema("arguments", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(30));
  }

  private static ModelUsage usage() {
    return new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L);
  }
}
