package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemHostedTool;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultReason;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnCapabilities;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** history Entry payload codec：标准形态、严格边界拒绝与老字段拒绝。 */
class HistoryEntryPayloadJsonCodecTest {
  private static final UUID OWNER_THREAD_ID = new UUID(0L, 1L);

  private static final String UUID_2 = "00000000-0000-0000-0000-000000000002";
  private static final String UUID_7 = "00000000-0000-0000-0000-000000000007";
  private static final String UUID_0 = "00000000-0000-0000-0000-000000000000";
  private static final HistoryEntryPayloadJsonCodec CODEC = new HistoryEntryPayloadJsonCodec();

  /** 毫秒精度错误指向实际无效的时间字段。 */
  @Test
  void attemptFailurePayloadNamesInvalidTimestamp() {
    ModelAttemptSnapshot attempt = new ModelAttemptSnapshot(1, 7, "partial", "thinking");
    ModelSelection model = ModelSelection.model("model", "v1");
    AssistantError error = new AssistantError("TRANSIENT", "down");
    Instant time = Instant.parse("2026-01-01T00:00:02Z");
    IllegalArgumentException requestedError =
        assertThrows(
            IllegalArgumentException.class,
            () -> new ModelAttemptFailurePayload(attempt, model, time.plusNanos(1), error, time));
    assertEquals("requestedAt must use millisecond precision", requestedError.getMessage());
    IllegalArgumentException retryError =
        assertThrows(
            IllegalArgumentException.class,
            () -> new ModelAttemptFailurePayload(attempt, model, null, error, time.plusNanos(1)));
    assertEquals("retryAt must use millisecond precision", retryError.getMessage());
  }

  @Test
  void preservesHostedToolDefinitionsInSystemPayload() {
    SystemHostedTool hostedTool =
        new SystemHostedTool(
            "web_search", "{\"type\":\"web_search_20250305\",\"name\":\"web_search\"}");
    SystemPayload payload =
        new SystemPayload(
            Map.of("agent", "[agent]"),
            List.of(),
            List.of(),
            List.of(),
            List.of(hostedTool),
            List.of(),
            true);

    SystemPayload decoded = (SystemPayload) CODEC.decode(EntryType.SYSTEM, CODEC.encode(payload));

    assertEquals(List.of(hostedTool), decoded.addedHostedTools());
    assertTrue(decoded.removedHostedTools().isEmpty());
  }

  @Test
  void preservesModelVisibleToolDefinitionsInSystemPayload() {
    ProviderToolDefinition tool =
        new ProviderToolDefinition(
            "read_file",
            "Read a file",
            new SchemaJsonCodec().encode(new InputSchema("arguments", Map.of(), Set.of(), false)));
    SystemPayload payload =
        new SystemPayload(
            Map.of("agent", "[agent]"),
            List.of(),
            List.of(tool),
            List.of(),
            List.of(),
            List.of(),
            true);

    SystemPayload decoded = (SystemPayload) CODEC.decode(EntryType.SYSTEM, CODEC.encode(payload));

    assertEquals(List.of(tool), decoded.addedTools());
    assertTrue(decoded.removedTools().isEmpty());
  }

  @Test
  void roundTripsPrivateMessageContextAndNativeToolCalls() {
    MessagePayload userPayload =
        new MessagePayload(
            user("request"), null, null, "<system-reminder>private</system-reminder>", List.of());
    NativeToolCall nativeCall =
        new NativeToolCall(
            "Bash", "{\"command\":\"pwd\"}", "~/project", "completed", 0, List.of("README.md"));
    MessagePayload assistantPayload =
        new MessagePayload(
            assistant("done"),
            metadata(GenerationStopReason.COMPLETE),
            null,
            null,
            List.of(nativeCall));

    MessagePayload decodedUser =
        (MessagePayload) CODEC.decode(EntryType.MESSAGE, CODEC.encode(userPayload));
    MessagePayload decodedAssistant =
        (MessagePayload) CODEC.decode(EntryType.MESSAGE, CODEC.encode(assistantPayload));

    assertEquals(userPayload, decodedUser);
    assertEquals(assistantPayload, decodedAssistant);
    assertTrue(CODEC.encode(userPayload).contains("injectedContext"));
    assertTrue(CODEC.encode(assistantPayload).contains("nativeToolCalls"));
  }

  @Test
  void rejectsPrivateMessageFieldsOnWrongRoles() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new MessagePayload(
                assistant("answer"),
                metadata(GenerationStopReason.COMPLETE),
                null,
                "private",
                List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new MessagePayload(
                user("request"),
                null,
                null,
                null,
                List.of(new NativeToolCall("Bash", "{}", null, "running", null, List.of()))));
  }

  @Test
  void roundTripsAllPayloadTypes() {
    BranchSettings settings = settings();
    EntryPayload root = new RootPayload(settings);
    EntryPayload system =
        new SystemPayload(Map.of("agent", "<agent>hello</agent>"), List.of(), List.of(), true);
    EntryPayload turnStart = new TurnStartPayload(TurnStartReason.INPUT, settings, OWNER_THREAD_ID);
    EntryPayload user =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new TextMessageContent("hello"),
                    ResourceMessageContent.media(
                        UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"), "reference.mp4"))),
            null,
            null);
    EntryPayload assistant =
        new MessagePayload(assistant("answer"), metadata(GenerationStopReason.COMPLETE), null);
    EntryPayload tool =
        new MessagePayload(
            toolMessage("call-1"),
            null,
            new ToolResultMetadata(
                new UUID(0L, 41L),
                id(2L),
                "call-1",
                0,
                ToolResultStatus.SUCCEEDED,
                false,
                null,
                null,
                null));
    EntryPayload custom =
        new CustomMessagePayload(
            CustomMessagePayload.CORE_CONTRIBUTOR_ID,
            CustomMessagePayload.CORE_CUSTOM_TYPE,
            CustomMessagePayload.CORE_RENDERER_KEY,
            user("system"),
            CustomMessagePayload.CORE_DETAILS_JSON);
    EntryPayload attemptFailure =
        new ModelAttemptFailurePayload(
            new ModelAttemptSnapshot(1, 7, "partial", "thinking"),
            ModelSelection.model("model", "v1"),
            null,
            new AssistantError("TRANSIENT", "down"),
            Instant.parse("2026-01-01T00:00:02Z"));
    EntryPayload error =
        new AssistantErrorPayload(
            new AssistantError("MODEL_FAILED", "down"),
            new ModelAttemptSnapshot(2, 9, "final partial", ""));
    EntryPayload aborted =
        new AssistantAbortedPayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("partial"))));
    EntryPayload turnEnd =
        new TurnEndPayload(id(7L), TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP, id(1L));

    for (EntryPayload payload :
        List.of(
            root,
            system,
            turnStart,
            user,
            assistant,
            tool,
            custom,
            attemptFailure,
            error,
            aborted,
            turnEnd)) {
      assertEquals(payload, CODEC.decode(payload.type(), CODEC.encode(payload)));
      assertEquals(payload, CODEC.decodeNode(payload.type(), CODEC.encodeNode(payload)));
    }
  }

  @Test
  void roundTripsSyntheticToolResultAndNullableSettings() {
    EntryPayload tool =
        new MessagePayload(
            toolMessage("call-1"),
            null,
            new ToolResultMetadata(
                null,
                id(2L),
                "call-1",
                1,
                ToolResultStatus.UNKNOWN,
                true,
                ToolResultReason.HISTORY_CUT,
                null,
                null));
    EntryPayload root = new RootPayload(settings());
    EntryPayload completedEnd =
        new TurnEndPayload(id(7L), TurnEndOutcome.COMPLETED, false, null, null);

    assertEquals(tool, CODEC.decode(EntryType.MESSAGE, CODEC.encode(tool)));
    assertEquals(root, CODEC.decode(EntryType.ROOT, CODEC.encode(root)));
    assertEquals(completedEnd, CODEC.decode(EntryType.TURN_END, CODEC.encode(completedEnd)));
  }

  /** ASSISTANT_ERROR message 与 ModelInvocationError 非 blank 契约对齐：超长含换行/首尾空白的完整正文 codec 无损往返。 */
  @Test
  void roundTripsAssistantErrorWithFullRawErrorMessage() {
    String body = "\nHTTP 404\n" + "x".repeat(64 * 1024) + "\n  ";
    EntryPayload payload =
        new AssistantErrorPayload(new AssistantError("INVALID_REQUEST", body), null);

    assertEquals(payload, CODEC.decode(payload.type(), CODEC.encode(payload)));
    assertEquals(payload, CODEC.decodeNode(payload.type(), CODEC.encodeNode(payload)));
  }

  /** 失败安全元数据随 attempt/终态历史往返，旧的仅 code/message 历史仍可读取。 */
  @Test
  void roundTripsFailureMetadataAndReadsLegacyAssistantError() {
    ModelFailureMetadata metadata =
        new ModelFailureMetadata(
            "openai",
            "model-1",
            false,
            120_000L,
            "request-1",
            "ray-1",
            ModelFailureMetadata.TransportStage.BEFORE_HEADERS);
    EntryPayload withMetadata =
        new AssistantErrorPayload(
            new AssistantError("TRANSIENT", "HTTP 503", "server_error", metadata), null);
    assertEquals(withMetadata, CODEC.decode(withMetadata.type(), CODEC.encode(withMetadata)));

    String oldPayload =
        "{\"error\":{\"code\":\"TRANSIENT\",\"message\":\"HTTP 503\"},\"attempt\":null}";
    EntryPayload legacy = CODEC.decode(EntryType.ASSISTANT_ERROR, oldPayload);
    assertNull(((AssistantErrorPayload) legacy).error().metadata());
    assertEquals(oldPayload, CODEC.encode(legacy));
  }

  /** ASSISTANT metadata 的流式生成计时可选可空：带计时精确往返，省略时解码为 null。 */
  @Test
  void roundTripsAssistantMetadataStreamTiming() {
    String omitted =
        "{\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"answer\"}]},"
            + "\"assistantMetadata\":{\"stopReason\":\"COMPLETE\",\"usage\":{\"inputTokens\":1,"
            + "\"outputTokens\":1,\"cacheReadTokens\":0,\"cacheWriteTokens\":0,"
            + "\"cacheWriteByTtl\":{},\"reasoningTokens\":0,\"providerTotalTokens\":2}},"
            + "\"toolResultMetadata\":null}";
    MessagePayload omittedPayload = (MessagePayload) CODEC.decode(EntryType.MESSAGE, omitted);
    assertNull(omittedPayload.assistantMetadata().decodeDurationMillis());
    assertEquals(omitted, CODEC.encode(omittedPayload));

    MessagePayload timed =
        new MessagePayload(
            assistant("answer"), metadata(GenerationStopReason.COMPLETE, 1234L), null);
    assertEquals(
        "{\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"answer\"}]},"
            + "\"assistantMetadata\":{\"stopReason\":\"COMPLETE\",\"usage\":{\"inputTokens\":1,"
            + "\"outputTokens\":1,\"cacheReadTokens\":0,\"cacheWriteTokens\":0,"
            + "\"cacheWriteByTtl\":{},\"reasoningTokens\":0,\"providerTotalTokens\":2},"
            + "\"decodeDurationMillis\":1234},\"toolResultMetadata\":null}",
        CODEC.encode(timed));
    assertEquals(timed, CODEC.decode(EntryType.MESSAGE, CODEC.encode(timed)));
  }

  /** 真实执行模型、请求起始时间、service tier 与 effort 随 assistant metadata 无损冻结。 */
  @Test
  void roundTripsAssistantMetadataPricingFactsAndEffort() {
    AssistantMessageMetadata metadata =
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE,
            new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
            null,
            ModelSelection.model("actual-model", "high"),
            Instant.parse("2026-01-01T00:00:05Z"),
            "priority",
            "high",
            null);
    MessagePayload payload = new MessagePayload(assistant("answer"), metadata, null);

    MessagePayload decoded =
        (MessagePayload) CODEC.decode(EntryType.MESSAGE, CODEC.encode(payload));

    assertEquals(metadata, decoded.assistantMetadata());
  }

  /** 历史解码不能静默丢弃曾经合法的退役快照。 */
  @Test
  void rejectsRetiredPricingField() {
    MessagePayload payload =
        new MessagePayload(assistant("answer"), metadata(GenerationStopReason.COMPLETE), null);
    String invalid =
        CODEC
            .encode(payload)
            .replace(
                "\"assistantMetadata\":{",
                "\"assistantMetadata\":{\"requestBodyPricing\":{\"" + "a".repeat(64) + "\":true},");
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.MESSAGE, invalid));
  }

  /** 测试意图：人工输入回执随结果迁入 Entry 元数据后必须可无损往返，并作为 runtime 元数据显式编码（不写进业务 details）。 */
  @Test
  void roundTripsAnsweredToolResultReceiptInsideMetadata() {
    ToolResultMetadata metadata =
        new ToolResultMetadata(
            new UUID(0L, 31L),
            new UUID(0L, 7L),
            "call-1",
            0,
            ToolResultStatus.SUCCEEDED,
            false,
            null,
            new ToolInputReceipt(new UUID(0L, 21L), "alice", Instant.parse("2026-09-27T00:00:00Z")),
            null);
    MessagePayload payload =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-1",
                        "ask_user",
                        "ask_user",
                        List.of(new TextMessageContent("{\"answers\":[[\"a\"]]}")),
                        false,
                        "{\"answers\":[[\"a\"]]}"))),
            null,
            metadata);

    String encoded = CODEC.encode(payload);

    assertTrue(
        encoded.contains(
            "\"inputReceipt\":{\"submissionId\":\"00000000-0000-0000-0000-000000000015\""));
    assertTrue(encoded.contains("\"invocationId\":\"00000000-0000-0000-0000-00000000001f\""));
    assertEquals(payload, CODEC.decode(EntryType.MESSAGE, encoded));
    // 没有回执的元数据仍然编码为显式 null，并保持往返。
    MessagePayload withoutReceipt =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-1",
                        "bash",
                        "bash",
                        List.of(new TextMessageContent("ok")),
                        false,
                        "{}"))),
            null,
            new ToolResultMetadata(
                new UUID(0L, 41L),
                new UUID(0L, 7L),
                "call-1",
                0,
                ToolResultStatus.SUCCEEDED,
                false,
                null,
                null,
                null));
    assertEquals(withoutReceipt, CODEC.decode(EntryType.MESSAGE, CODEC.encode(withoutReceipt)));
    assertTrue(CODEC.encode(withoutReceipt).contains("\"inputReceipt\":null"));
  }

  /** 测试意图：真实 ToolResult 必须能携带完整的冻结 ToolBinding 完整往返，并作为 metadata 严格编码。 */
  @Test
  void roundTripsToolResultWithDurableBinding() {
    ToolBinding binding =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "custom_tool",
                    "Custom desc",
                    "custom_tool",
                    new InputSchema("arguments", Map.of(), Set.of(), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(30)),
                ToolVisibility.SELECTABLE),
            new ContributorBinding("core", "custom-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolResultMetadata metadata =
        new ToolResultMetadata(
            new UUID(0L, 41L),
            new UUID(0L, 7L),
            "call-1",
            0,
            ToolResultStatus.SUCCEEDED,
            false,
            null,
            null,
            binding.descriptor().name());

    MessagePayload payload =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-1",
                        "custom_tool",
                        "custom_tool",
                        List.of(new TextMessageContent("success")),
                        false,
                        "{}"))),
            null,
            metadata);

    String encoded = CODEC.encode(payload);
    assertTrue(encoded.contains("\"toolName\":\"custom_tool\""));

    MessagePayload decoded = (MessagePayload) CODEC.decode(EntryType.MESSAGE, encoded);
    assertEquals(payload, decoded);
    assertEquals(binding.descriptor().name(), decoded.toolResultMetadata().toolName());
  }

  /** 意图：decodeDurationMillis 的严格边界——非负整数与显式 null 合法，负值、非整数、非数字类型与未知字段一律拒绝。 */
  @Test
  void rejectsAssistantMetadataDecodeDurationViolations() {
    String prefix =
        "{\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]},"
            + "\"assistantMetadata\":";
    String suffix = ",\"toolResultMetadata\":null}";
    String base =
        "{\"stopReason\":\"COMPLETE\",\"usage\":{\"inputTokens\":1,\"outputTokens\":1,"
            + "\"cacheReadTokens\":0,\"cacheWriteTokens\":0,\"cacheWriteByTtl\":{},"
            + "\"reasoningTokens\":0,\"providerTotalTokens\":2}";

    assertEquals(
        0L,
        ((MessagePayload)
                CODEC.decode(
                    EntryType.MESSAGE, prefix + base + ",\"decodeDurationMillis\":0}" + suffix))
            .assistantMetadata()
            .decodeDurationMillis());
    assertNull(
        ((MessagePayload)
                CODEC.decode(
                    EntryType.MESSAGE, prefix + base + ",\"decodeDurationMillis\":null}" + suffix))
            .assistantMetadata()
            .decodeDurationMillis());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE, prefix + base + ",\"decodeDurationMillis\":-1}" + suffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE, prefix + base + ",\"decodeDurationMillis\":1.5}" + suffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE, prefix + base + ",\"decodeDurationMillis\":\"12\"}" + suffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE, prefix + base + ",\"decodeDurationMillis\":true}" + suffix));
    // 可选字段不放松未知字段拒绝。
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.MESSAGE, prefix + base + ",\"extra\":1}" + suffix));
    // 超出 long 范围的整数同样被拒绝（不静默截断）。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                prefix + base + ",\"decodeDurationMillis\":9223372036854775808}" + suffix));
  }

  @Test
  void encodesCanonicalFieldOrder() {
    assertEquals(
        "{\"settings\":{\"agentName\":\"coding\",\"execution\":{"
            + "\"driver\":\"fake\",\"settings\":{}}"
            + "}}",
        CODEC.encode(new RootPayload(settings())));
    assertEquals(
        "{\"reason\":\"INPUT\",\"settings\":{\"agentName\":\"coding\",\"execution\":{"
            + "\"driver\":\"fake\",\"settings\":{}}"
            + "},"
            + "\"ownerThreadId\":\""
            + OWNER_THREAD_ID
            + "\",\"contextWindow\":4096,\"maxOutputTokens\":1024,\"compaction\":null"
            + ",\"executedSelection\":null,\"capabilities\":null}",
        CODEC.encode(
            new TurnStartPayload(
                TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, 4096, 1024, null, null)));
    assertEquals(
        "{\"contributorId\":\"core\",\"customType\":\"message\",\"rendererKey\":\"message\","
            + "\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"sys\"}]},"
            + "\"details\":{}}",
        CODEC.encode(
            new CustomMessagePayload(
                CustomMessagePayload.CORE_CONTRIBUTOR_ID,
                CustomMessagePayload.CORE_CUSTOM_TYPE,
                CustomMessagePayload.CORE_RENDERER_KEY,
                user("sys"),
                CustomMessagePayload.CORE_DETAILS_JSON)));
    assertEquals(
        "{\"turnStartEntryId\":\""
            + UUID_7
            + "\",\"outcome\":\"COMPLETED\",\"continueModel\":true,"
            + "\"reason\":null,\"closeRequestId\":null}",
        CODEC.encode(new TurnEndPayload(id(7L), TurnEndOutcome.COMPLETED, true, null, null)));
    assertEquals(
        "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"hi\"}]},"
            + "\"assistantMetadata\":null,\"toolResultMetadata\":null}",
        CODEC.encode(new MessagePayload(user("hi"), null, null)));
    assertEquals(
        "{\"attempt\":{\"attempt\":1,\"sequence\":7,\"text\":\"partial\",\"thinking\":\"\"},"
            + "\"model\":{\"modelName\":\"model\",\"variant\":\"v1\"},"
            + "\"requestedAt\":null,"
            + "\"error\":{\"code\":\"TRANSIENT\",\"message\":\"down\"},"
            + "\"retryAt\":\"2026-01-01T00:00:02Z\"}",
        CODEC.encode(
            new ModelAttemptFailurePayload(
                new ModelAttemptSnapshot(1, 7, "partial", ""),
                ModelSelection.model("model", "v1"),
                null,
                new AssistantError("TRANSIENT", "down"),
                Instant.parse("2026-01-01T00:00:02Z"))));
    assertEquals(
        "{\"error\":{\"code\":\"MODEL_FAILED\",\"message\":\"down\"},"
            + "\"attempt\":{\"attempt\":2,\"sequence\":9,\"text\":\"final\",\"thinking\":\"\"}}",
        CODEC.encode(
            new AssistantErrorPayload(
                new AssistantError("MODEL_FAILED", "down"),
                new ModelAttemptSnapshot(2, 9, "final", ""))));
  }

  @Test
  void turnCapabilitiesStoreTheFrozenImageInputTier() {
    TurnStartPayload payload =
        new TurnStartPayload(
            TurnStartReason.INPUT,
            settings(),
            OWNER_THREAD_ID,
            4096,
            1024,
            null,
            null,
            new TurnCapabilities(List.of(), TurnMediaCapabilities.NONE, ImageInputTier.P720));

    String encoded = CODEC.encode(payload);
    assertFalse(encoded.contains("toolNames"));
    assertFalse(encoded.contains("toolBindings"));
    assertTrue(encoded.contains("\"imageInputTier\":\"720P\""));
    assertEquals(payload, CODEC.decode(EntryType.TURN_START, encoded));

    // 非空能力对象缺少冻结档位时不能解码成 1080P。
    var error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CODEC.decode(
                    EntryType.TURN_START, encoded.replace(",\"imageInputTier\":\"720P\"", "")));
    assertTrue(error.getMessage().contains("imageInputTier"));
  }

  /** 模型回退的 turn 记录实际调用的型号；settings 保持 Thread 自己的设置。 */
  @Test
  void roundTripsTurnStartFallbackModelAndRejectsInvalidShapes() {
    ExecutionSelection fallback = new ExecutionSelection("fake", "{\"model\":\"gpt-5\"}");
    TurnStartPayload resolved =
        new TurnStartPayload(
            TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, 4096, 1024, null, fallback);
    assertEquals(resolved, CODEC.decode(EntryType.TURN_START, CODEC.encode(resolved)));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnStartPayload(
                TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, null, null, null, fallback));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnStartPayload(
                TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, 4096, 1024, null, MODEL));
  }

  @Test
  void roundTripsMinimalCompactionPayload() {
    // Durable result 只保存 summaryText；phase/trigger/cut 位于 enclosing TURN_START。
    // 纯摘要组装没有真实模型用量，metadata 必须显式为 null 而不是被伪造。
    CompactionPayload payload = new CompactionPayload("structured summary", null);

    assertEquals(
        "{\"summaryText\":\"structured summary\",\"assistantMetadata\":null}",
        CODEC.encode(payload));
    assertEquals(payload, CODEC.decode(EntryType.COMPACTION, CODEC.encode(payload)));
    assertEquals(payload, CODEC.decodeNode(EntryType.COMPACTION, CODEC.encodeNode(payload)));
  }

  @Test
  void roundTripsCompactionPayloadWithOriginalProviderMetadata() {
    // 正式模型输出的压缩结果把原始 stopReason/usage/decodeDuration metadata 一起 durable。
    CompactionPayload payload =
        new CompactionPayload("structured summary", metadata(GenerationStopReason.COMPLETE, 42L));

    assertEquals(payload, CODEC.decode(EntryType.COMPACTION, CODEC.encode(payload)));
    assertEquals(payload, CODEC.decodeNode(EntryType.COMPACTION, CODEC.encodeNode(payload)));
  }

  @Test
  void roundTripsCompactionStartMetadataInsideTurnStart() {
    // A completed compaction freezes its trigger, execution, budget, and branch identities on
    // TURN_START.
    CompactionStart start =
        new CompactionStart(CompactionTrigger.MANUAL, MODEL, 2048L, id(50L), id(3L), id(2L));
    TurnStartPayload payload =
        new TurnStartPayload(
            TurnStartReason.COMPACTION, settings(), OWNER_THREAD_ID, 4096, 1024, start, null);

    assertEquals(payload, CODEC.decode(EntryType.TURN_START, CODEC.encode(payload)));
    assertEquals(payload, CODEC.decodeNode(EntryType.TURN_START, CODEC.encodeNode(payload)));

    // pending compaction start（run group 全 null）往返
    CompactionStart pending = CompactionStart.pending(CompactionTrigger.MANUAL, id(4L));
    TurnStartPayload pendingPayload =
        new TurnStartPayload(
            TurnStartReason.COMPACTION, settings(), OWNER_THREAD_ID, 4096, 1024, pending, null);

    assertEquals(pendingPayload, CODEC.decode(EntryType.TURN_START, CODEC.encode(pendingPayload)));
    assertEquals(
        pendingPayload, CODEC.decodeNode(EntryType.TURN_START, CODEC.encodeNode(pendingPayload)));

    CompactionStart nativeRequest = CompactionStart.nativeRequest();
    TurnStartPayload nativePayload =
        new TurnStartPayload(
            TurnStartReason.COMPACTION,
            settings(),
            OWNER_THREAD_ID,
            null,
            null,
            nativeRequest,
            null);
    assertEquals(nativePayload, CODEC.decode(EntryType.TURN_START, CODEC.encode(nativePayload)));
    assertEquals(
        nativePayload, CODEC.decodeNode(EntryType.TURN_START, CODEC.encodeNode(nativePayload)));
    assertTrue(CODEC.encode(nativePayload).contains("\"mode\":\"NATIVE\""));
  }

  @Test
  void compactionCodecRejectsUnknownAndWrongTypedFields() {
    String canonical = "{\"summaryText\":\"summary\",\"assistantMetadata\":null}";
    assertEquals(
        new CompactionPayload("summary", null), CODEC.decode(EntryType.COMPACTION, canonical));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.COMPACTION,
                "{\"summaryText\":\"summary\",\"assistantMetadata\":null,\"tokensBefore\":500}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.COMPACTION, "{\"summaryText\":5,\"assistantMetadata\":null}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.COMPACTION, "{\"summaryText\":\" \",\"assistantMetadata\":null}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.COMPACTION,
                "{\"summaryText\":\"a\",\"summaryText\":\"b\",\"assistantMetadata\":null}"));
    // 必须显式声明 assistantMetadata：缺失即损坏数据，确定性拒绝。
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.COMPACTION, "{\"summaryText\":\"summary\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.COMPACTION, "{\"summaryText\":\"summary\",\"assistantMetadata\":\"x\"}"));
  }

  @Test
  void rejectsDuplicateFieldsAndTrailingTokens() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentName\":\"a\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"},"
                    + "\"environmentName\":null,"
                    + "\"settings\":{\"agentName\":\"b\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"},"
                    + "\"environmentName\":null}}"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{\"settings\":{}} {}"));
  }

  /** 测试意图：branch settings 缺失 environmentName 或格式非法必须严格拒绝。 */
  @Test
  void rejectsBranchSettingsWithoutEnvironmentNameOrInvalidFormat() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentName\":\"a\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentName\":\"a\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}"
                    + ",\"environmentName\":\" \"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentName\":\"a\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}"
                    + ",\"environmentName\":\"env/a\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentName\":\"a\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}"
                    + ",\"environmentName\":5}}"));
    // 正例：canonical 环境名往返，且 null 与文本都会被精确保留。
    assertEquals(
        new RootPayload(settings()),
        CODEC.decode(EntryType.ROOT, CODEC.encode(new RootPayload(settings()))));
  }

  @Test
  void rejectsUnknownMissingAndWrongTypedFields() {
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.ROOT, "{\"settings\":{},\"extra\":1}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentName\":\"a\",\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"},"
                    + "\"unexpected\":null},\"subagentContext\":null}"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{}"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "[]"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{\"settings\":\"x\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_START,
                "{\"reason\":5,\"settings\":{\"agentName\":\"a\","
                    + "\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_START,
                "{\"reason\":\"INPUT\",\"settings\":{\"agentName\":\"a\","
                    + "\"model\":[\"p\"]}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_START,
                "{\"reason\":\"INPUT\",\"settings\":{\"agentName\":5,"
                    + "\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}}"));
    // 未知字段严格拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_START,
                "{\"reason\":\"INPUT\",\"settings\":{\"unknownField\":\"../outside\","
                    + "\"agentName\":\"a\",\"model\":{\"modelName\":\"m\","
                    + "\"variant\":\"v\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_START,
                "{\"reason\":\"INPUT\",\"settings\":{\"unknownField\":5,"
                    + "\"agentName\":\"a\","
                    + "\"model\":{\"modelName\":\"m\",\"variant\":\"v\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_START,
                "{\"reason\":\"INPUT\",\"settings\":{\"agentName\":\" \","
                    + "\"model\":{"
                    + "\"modelName\":\"m\",\"variant\":\"v\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                "{\"message\":{},\"assistantMetadata\":null,\"toolResultMetadata\":null}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]},"
                    + "\"assistantMetadata\":\"x\",\"toolResultMetadata\":null}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]},"
                    + "\"assistantMetadata\":null,\"toolResultMetadata\":5}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(EntryType.ASSISTANT_ERROR, "{\"error\":{\"code\":5,\"message\":\"m\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ASSISTANT_ERROR,
                "{\"error\":{\"code\":\"lowercase\",\"message\":\"m\"}}"));
    // message 仅要求非 blank：首尾空白与长度均原样保留（与 ModelInvocationError 契约一致）。
    AssistantErrorPayload padded =
        (AssistantErrorPayload)
            CODEC.decode(
                EntryType.ASSISTANT_ERROR,
                "{\"error\":{\"code\":\"CODE\",\"message\":\" m\"},\"attempt\":null}");
    assertEquals(" m", padded.error().message());
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.ASSISTANT_ERROR, "{\"error\":[]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                "{\"turnStartEntryId\":\""
                    + UUID_7
                    + "\",\"outcome\":\"COMPLETED\","
                    + "\"continueModel\":\"yes\",\"reason\":null,\"closeRequestId\":null}"));
  }

  @Test
  void rejectsUnknownEnumsAndInvalidCanonicalIds() {
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.TURN_START, rootSettingsWith("{\"reason\":\"FOO\",")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith("{\"turnStartEntryId\":\"" + UUID_7 + "\",\"outcome\":\"FOO\",")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith("{\"turnStartEntryId\":\"not-a-uuid\",\"outcome\":\"COMPLETED\",")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith("{\"turnStartEntryId\":\"abc\",\"outcome\":\"COMPLETED\",")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith("{\"turnStartEntryId\":7,\"outcome\":\"COMPLETED\",")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith(
                    "{\"turnStartEntryId\":\""
                        + UUID_7
                        + "\",\"outcome\":\"COMPLETED\","
                        + "\"continueModel\":true,\"reason\":5,")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith(
                    "{\"turnStartEntryId\":\""
                        + UUID_7
                        + "\",\"outcome\":\"COMPLETED\","
                        + "\"continueModel\":true,\"reason\":null,\"closeRequestId\":5}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                "{\"turnStartEntryId\":\""
                    + UUID_7
                    + "\",\"outcome\":\"COMPLETED\",\"continueModel\":true,"
                    + "\"reason\":null,\"closeRequestId\":\" close\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                "{\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]},"
                    + "\"assistantMetadata\":{\"stopReason\":\"FOO\",\"usage\":{\"inputTokens\":1,"
                    + "\"outputTokens\":1,\"cacheReadTokens\":0,\"cacheWriteTokens\":0,"
                    + "\"cacheWriteByTtl\":{},\"reasoningTokens\":0,\"providerTotalTokens\":2}},"
                    + "\"toolResultMetadata\":null}"));
  }

  @Test
  void rejectsToolResultMetadataViolations() {
    String toolMessageJson =
        "{\"message\":{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"call-1\","
            + "\"toolName\":\"read\",\"contents\":[{\"type\":\"text\",\"text\":\"ok\"}],\"error\":false,"
            + "\"detailsJson\":\"{}\"}]},\"assistantMetadata\":null,";
    String validSuffix =
        ",\"inputReceipt\":null,\"invocationId\":\"" + UUID_7 + "\",\"binding\":null}}";

    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_0
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":-1,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"FOO\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":true,\"reason\":\"HISTORY_CUT\""
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-9\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\"00000000-0000-0000-0000-000000000007\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":5"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":99999999999999,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":\"x\",\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null"
                    + validSuffix));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.MESSAGE, toolMessageJson + "\"toolResultMetadata\":[]}"));

    // 缺少 binding 字段
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null,\"inputReceipt\":null,\"invocationId\":\""
                    + UUID_7
                    + "\"}}"));

    // binding 类型错误
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"synthetic\":false,\"reason\":null,\"inputReceipt\":null,\"invocationId\":\""
                    + UUID_7
                    + "\",\"binding\":123}}"));

    // synthetic 结果携带非空 binding 被拒绝
    String validBindingJson =
        "{\"definition\":{\"descriptor\":{\"name\":\"read\",\"description\":\"read\","
            + "\"rendererKey\":\"read\",\"sideEffect\":\"READ_ONLY\",\"defaultTimeoutMillis\":30000,"
            + "\"inputSchema\":{\"type\":\"object\",\"description\":\"arguments\",\"properties\":{},\"required\":[],\"additionalProperties\":false}},"
            + "\"visibility\":\"SELECTABLE\"},\"contributor\":{\"contributorId\":\"core\",\"localName\":\"read\"},"
            + "\"environmentSupport\":\"NONE\",\"environmentId\":null,\"environmentName\":null}";
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.MESSAGE,
                toolMessageJson
                    + "\"toolResultMetadata\":{\"assistantEntryId\":\""
                    + UUID_2
                    + "\",\"toolCallId\":\"call-1\",\"callIndex\":0,\"status\":\"UNKNOWN\",\"synthetic\":true,\"reason\":\"HISTORY_CUT\",\"inputReceipt\":null,\"invocationId\":null,\"binding\":"
                    + validBindingJson
                    + "}}"));
  }

  @Test
  void rejectsWrongTypeDispatchAndMalformedJson() {
    String rootJson = CODEC.encode(new RootPayload(settings()));
    String messageJson = CODEC.encode(new MessagePayload(user("hi"), null, null));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.MESSAGE, rootJson));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, messageJson));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "null"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, ""));
    assertThrows(NullPointerException.class, () -> CODEC.encode(null));
    assertThrows(NullPointerException.class, () -> CODEC.encodeNode(null));
    assertThrows(NullPointerException.class, () -> CODEC.decode(null, rootJson));
    assertThrows(NullPointerException.class, () -> CODEC.decode(EntryType.ROOT, null));
    assertThrows(
        NullPointerException.class,
        () -> CODEC.decodeNode(null, HistoryValueCodecs.NODES.objectNode()));
  }

  @Test
  void rejectsMalformedCustomMessageShapes() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"contributorId\":\"core\",\"customType\":\"message\",\"rendererKey\":\"message\","
                    + "\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"s\"}]}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"contributorId\":\"core\",\"customType\":\"message\",\"rendererKey\":\"message\","
                    + "\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"s\"}]},"
                    + "\"details\":[]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"contributorId\":\"core\",\"customType\":\"message\",\"rendererKey\":\"Message\","
                    + "\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"s\"}]},"
                    + "\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"contributorId\":\"core\",\"customType\":\"message\",\"rendererKey\":\"message\","
                    + "\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"s\"}]},"
                    + "\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"contributorId\":\"core\",\"customType\":\"message\",\"rendererKey\":\"message\","
                    + "\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"s\"}]},"
                    + "\"details\":{},\"unexpected\":1}"));
  }

  @Test
  void rejectsAssistantMetadataViolations() {
    String prefix =
        "{\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]},"
            + "\"assistantMetadata\":";
    String suffix = ",\"toolResultMetadata\":null}";
    String metadata =
        "{\"stopReason\":\"COMPLETE\",\"usage\":{\"inputTokens\":%s,\"outputTokens\":1,"
            + "\"cacheReadTokens\":0,\"cacheWriteTokens\":0,\"cacheWriteByTtl\":{},"
            + "\"reasoningTokens\":0,\"providerTotalTokens\":2}}";
    // 先证明其它字段合法，避免非法 stopReason 让用量校验用例提前通过。
    MessagePayload valid =
        (MessagePayload) CODEC.decode(EntryType.MESSAGE, prefix + metadata.formatted("1") + suffix);
    assertEquals(new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L), valid.assistantMetadata().usage());
    IllegalArgumentException missingUsage =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CODEC.decode(
                    EntryType.MESSAGE,
                    prefix + "{\"stopReason\":\"COMPLETE\",\"usage\":{}}" + suffix));
    assertTrue(missingUsage.getMessage().contains("assistantMetadata.usage"));
    for (String invalidInput : List.of("-1", "99999999999999999999", "\"x\"")) {
      IllegalArgumentException invalidUsage =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  CODEC.decode(
                      EntryType.MESSAGE, prefix + metadata.formatted(invalidInput) + suffix));
      assertEquals(
          "assistantMetadata.usage.inputTokens must be a non-negative integer",
          invalidUsage.getMessage());
    }
  }

  /**
   * 测试意图：NOTIFICATION Entry 四字段严格往返，canonical 字段序固定为 {@code
   * {notificationId,kind,sourceThreadId,message}}，message 只允许 USER 角色。
   */
  @Test
  void roundTripsNotificationPayloadWithStrictFieldOrder() {
    NotificationPayload payload =
        new NotificationPayload(
            new UUID(0L, 21L),
            NotificationKind.JOB_RESULT,
            new UUID(0L, 7L),
            user("child finished"),
            new JobReceipt(
                "job",
                JobKind.SUBAGENT,
                JobStatus.COMPLETED,
                "agent",
                null,
                null,
                null,
                null,
                null));
    String json = CODEC.encode(payload);
    assertEquals(
        "{\"notificationId\":\"00000000-0000-0000-0000-000000000015\","
            + "\"kind\":\"JOB_RESULT\","
            + "\"sourceThreadId\":\"00000000-0000-0000-0000-000000000007\","
            + "\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\","
            + "\"text\":\"child finished\"}]},\"job\":{\"jobId\":\"job\",\"kind\":\"SUBAGENT\",\"status\":\"COMPLETED\",\"title\":\"agent\"}}",
        json);
    assertEquals(payload, CODEC.decode(EntryType.NOTIFICATION, json));
    assertEquals(payload, CODEC.decodeNode(EntryType.NOTIFICATION, CODEC.encodeNode(payload)));
    // 通知类型是受限枚举：TASK_BUDGET 同样精确编码/解码，不落回自由文本。
    NotificationPayload budget =
        new NotificationPayload(
            new UUID(0L, 22L),
            NotificationKind.TASK_BUDGET,
            new UUID(0L, 7L),
            user("budget"),
            null);
    assertEquals(budget, CODEC.decode(EntryType.NOTIFICATION, CODEC.encode(budget)));
  }

  /** 测试意图：非 USER 角色的 NOTIFICATION 必须被拒绝，禁止把 assistant/tool 消息伪装成系统通知。 */
  @Test
  void rejectsNotificationWithNonUserMessageRole() {
    String assistantMessage =
        "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]}";
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.NOTIFICATION, notificationJson(assistantMessage)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NotificationPayload(
                new UUID(0L, 21L),
                NotificationKind.JOB_RESULT,
                new UUID(0L, 7L),
                assistant("x"),
                new JobReceipt(
                    "job",
                    JobKind.SUBAGENT,
                    JobStatus.COMPLETED,
                    "agent",
                    null,
                    null,
                    null,
                    null,
                    null)));
  }

  /** 测试意图：NOTIFICATION 四字段全必填；缺失、未知、kind 越界与类型错误都必须严格拒绝且不丢字段。 */
  @Test
  void rejectsNotificationMissingUnknownOrWrongTypedFields() {
    String message = "{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"n\"}]}";
    String id21 = "\"notificationId\":\"00000000-0000-0000-0000-000000000015\"";
    String kind = "\"kind\":\"JOB_RESULT\"";
    String id7 = "\"sourceThreadId\":\"00000000-0000-0000-0000-000000000007\"";
    String msg = "\"message\":" + message;

    for (String json :
        List.of(
            "{" + kind + "," + id7 + "," + msg + "}", // 缺 notificationId
            "{" + id21 + "," + id7 + "," + msg + "}", // 缺 kind
            "{" + id21 + "," + kind + "," + msg + "}", // 缺 sourceThreadId
            "{" + id21 + "," + kind + "," + id7 + "}", // 缺 message
            "{" + id21 + "," + kind + "," + id7 + "," + msg + ",\"extra\":1}", // 未知字段
            "{" + id21 + ",\"kind\":\"BOGUS\"," + id7 + "," + msg + "}", // kind 越界
            "{" + id21 + ",\"kind\":\"subagent_result\"," + id7 + "," + msg + "}", // kind 大小写不放松
            "{\"notificationId\":\"not-a-uuid\"," + kind + "," + id7 + "," + msg + "}",
            "{" + id21 + "," + kind + ",\"sourceThreadId\":\"not-a-uuid\"," + msg + "}",
            "{" + id21 + "," + kind + "," + id7 + ",\"message\":5}",
            "{" + id21 + "," + kind + "," + id7 + ",\"message\":\"text\"}")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CODEC.decode(EntryType.NOTIFICATION, json),
          "NOTIFICATION must reject: " + json);
    }
  }

  private static String notificationJson(String messageJson) {
    return "{\"notificationId\":\"00000000-0000-0000-0000-000000000015\","
        + "\"kind\":\"JOB_RESULT\","
        + "\"sourceThreadId\":\"00000000-0000-0000-0000-000000000007\","
        + "\"message\":"
        + messageJson
        + "}";
  }

  /** TURN_END 的 requiredPositiveId / nullablePositiveId 只接受 canonical UUID 文本：短写与大写都被拒绝。 */
  @Test
  void rejectsNonCanonicalUuidText() {
    for (String nonCanonical : List.of("1-1-1-1-1", "00000000-0000-0000-0000-00000000000A")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              CODEC.decode(
                  EntryType.TURN_END,
                  turnEndWith(
                      "{\"turnStartEntryId\":\""
                          + nonCanonical
                          + "\",\"outcome\":\"COMPLETED\",")));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              CODEC.decode(
                  EntryType.TURN_END,
                  turnEndWith(
                      "{\"turnStartEntryId\":\""
                          + UUID_7
                          + "\",\"outcome\":\"COMPLETED\","
                          + "\"continueModel\":true,\"reason\":null,\"closeRequestId\":\""
                          + nonCanonical
                          + "\"}")));
    }
  }

  private static String rootSettingsWith(String reasonField) {
    return reasonField
        + "\"settings\":{\"agentName\":\"a\","
        + "\"model\":{\"modelName\":\"m\",\"variant\":\"v\"}}";
  }

  private static String turnEndWith(String prefix) {
    return prefix + "\"continueModel\":true,\"reason\":null,\"closeRequestId\":null}";
  }

  private static AgentMessage user(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private static AgentMessage assistant(String text) {
    return new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text)));
  }

  private static AgentMessage toolMessage(String toolCallId) {
    return new AgentMessage(
        AgentMessageRole.TOOL,
        List.of(
            new ToolResultMessageContent(
                toolCallId, "read", "read", List.of(new TextMessageContent("ok")), false, "{}")));
  }

  private static AssistantMessageMetadata metadata(GenerationStopReason reason) {
    ModelUsage usage = new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L);
    return new AssistantMessageMetadata(reason, usage);
  }

  private static AssistantMessageMetadata metadata(
      GenerationStopReason reason, Long decodeDurationMillis) {
    AssistantMessageMetadata base = metadata(reason);
    return new AssistantMessageMetadata(base.stopReason(), base.usage(), decodeDurationMillis);
  }

  private static final ExecutionSelection MODEL = new ExecutionSelection("fake", "{}");

  private static BranchSettings settings() {
    return new BranchSettings("coding", MODEL);
  }

  /** CUSTOM_MESSAGE 的 details 自由 JSON number 以 BigDecimal 保留精度，1e309/1e-324 不得失真。 */
  /** SYSTEM 每个集合字段的错误文案；baseline 的类型错误只在六个集合都读通后才出现。 */
  @Test
  void rejectsWrongTypedSystemFieldsAndChecksBaselineLast() {
    String validCollections =
        "\"sections\":{},\"removedSections\":[],\"addedTools\":[],\"removedTools\":[],"
            + "\"addedHostedTools\":[],\"removedHostedTools\":[]";
    assertEquals(
        "SYSTEM.sections values must be non-blank text",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{\"a\":\" \"},\"removedSections\":[],\"addedTools\":[],"
                            + "\"removedTools\":[],\"addedHostedTools\":[],\"removedHostedTools\":[],"
                            + "\"baseline\":true}"))
            .getMessage());
    assertEquals(
        "SYSTEM.removedSections must be an array",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{},\"removedSections\":{},\"addedTools\":[],\"removedTools\":[],"
                            + "\"addedHostedTools\":[],\"removedHostedTools\":[],\"baseline\":true}"))
            .getMessage());
    assertEquals(
        "SYSTEM.removedSections[] must be text",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{},\"removedSections\":[1],\"addedTools\":[],"
                            + "\"removedTools\":[],\"addedHostedTools\":[],\"removedHostedTools\":[],"
                            + "\"baseline\":true}"))
            .getMessage());
    assertEquals(
        "systemToolDefinition must be a JSON object",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{},\"removedSections\":[],\"addedTools\":[5],"
                            + "\"removedTools\":[],\"addedHostedTools\":[],\"removedHostedTools\":[],"
                            + "\"baseline\":true}"))
            .getMessage());
    assertEquals(
        "SYSTEM.addedHostedTools[] unexpected fields: [name] (expected [name, definitionJson])",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{},\"removedSections\":[],\"addedTools\":[],\"removedTools\":[],"
                            + "\"addedHostedTools\":[{\"name\":\"n\"}],\"removedHostedTools\":[],"
                            + "\"baseline\":true}"))
            .getMessage());
    assertEquals(
        "SYSTEM.baseline must be boolean",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM, "{" + validCollections + ",\"baseline\":\"yes\"}"))
            .getMessage());
    // 基线顺序：baseline 非布尔且另有字段非法时，报的是另一个字段的错误。
    assertEquals(
        "SYSTEM.sections values must be non-blank text",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{\"a\":\" \"},\"removedSections\":[],\"addedTools\":[],"
                            + "\"removedTools\":[],\"addedHostedTools\":[],\"removedHostedTools\":[],"
                            + "\"baseline\":\"yes\"}"))
            .getMessage());
    assertEquals(
        "SYSTEM.removedSections[] must be text",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    CODEC.decode(
                        EntryType.SYSTEM,
                        "{\"sections\":{},\"removedSections\":[1],\"addedTools\":[],"
                            + "\"removedTools\":[],\"addedHostedTools\":[],\"removedHostedTools\":[],"
                            + "\"baseline\":\"yes\"}"))
            .getMessage());
  }

  @Test
  void preservesCustomMessageDetailsNumberPrecision() {
    String detailsJson = "{\"big\":1E+309,\"tiny\":1E-324}";
    EntryPayload payload =
        new CustomMessagePayload("core", "message", "message", user("system"), detailsJson);

    String encoded = CODEC.encode(payload);

    assertTrue(encoded.contains("1E+309"), encoded);
    assertTrue(encoded.contains("1E-324"), encoded);
    assertFalse(encoded.contains("Infinity"), encoded);
    assertEquals(payload, CODEC.decode(EntryType.CUSTOM_MESSAGE, encoded));
  }
}
