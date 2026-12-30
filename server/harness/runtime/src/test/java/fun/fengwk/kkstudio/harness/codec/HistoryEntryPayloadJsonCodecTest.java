package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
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
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemHostedTool;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultReason;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/** history Entry payload codec：标准形态、严格边界拒绝与老字段拒绝。 */
class HistoryEntryPayloadJsonCodecTest {
  private static final Long OWNER_THREAD_ID = TestIds.id(1L);
  private static final Long CODING_AGENT_ID = TestIds.id(0xa1L);
  private static final String CODING_AGENT_ID_JSON = "161";

  private static final String ID_2 = "2";
  private static final String ID_7 = "7";
  private static final HistoryEntryPayloadJsonCodec CODEC = new HistoryEntryPayloadJsonCodec();

  /** 毫秒精度错误指向实际无效的时间字段。 */
  @Test
  void attemptFailurePayloadNamesInvalidTimestamp() {
    ModelAttemptSnapshot attempt = new ModelAttemptSnapshot(1, 7, "partial", "thinking");
    ModelSelection model = ModelSelection.model(21L, "v1");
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
                    ResourceMessageContent.media(TestIds.key(1000L), "reference.mp4"))),
            null,
            null);
    EntryPayload assistant =
        new MessagePayload(assistant("answer"), metadata(GenerationStopReason.COMPLETE), null);
    EntryPayload tool =
        new MessagePayload(
            toolMessage("call-1"),
            null,
            new ToolResultMetadata(
                TestIds.id(41L), id(2L), 0, ToolResultStatus.SUCCEEDED, null, null));
    EntryPayload custom = new CustomMessagePayload(user("system"));
    EntryPayload attemptFailure =
        new ModelAttemptFailurePayload(
            new ModelAttemptSnapshot(1, 7, "partial", "thinking"),
            ModelSelection.model(21L, "v1"),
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
        new TurnEndPayload(id(7L), TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP);
    EntryPayload stop = new StopPayload(TurnEndReason.USER_STOP, OWNER_THREAD_ID);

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
            turnEnd,
            stop)) {
      assertEquals(payload, CODEC.decode(payload.type(), CODEC.encode(payload)));
      assertEquals(payload, CODEC.decodeNode(payload.type(), CODEC.encodeNode(payload)));
    }
  }

  /** ToolResult metadata 只编码 durable 事实，字段集合固定。 */
  @Test
  void encodesToolResultMetadataWithExactFieldSetAndValues() {
    Long invocationId = TestIds.id(41L);
    Long assistantEntryId = TestIds.id(7L);
    MessagePayload payload =
        new MessagePayload(
            toolMessage("call-1"),
            null,
            new ToolResultMetadata(
                invocationId, assistantEntryId, 2, ToolResultStatus.SUCCEEDED, null, null));

    ObjectNode encoded = CODEC.encodeNode(payload);
    ObjectNode metadata = (ObjectNode) encoded.get("toolResultMetadata");
    LinkedHashSet<String> fields = new LinkedHashSet<>();
    metadata.propertyNames().forEach(fields::add);

    assertEquals(
        Set.of("assistantEntryId", "callIndex", "status", "reason", "inputReceipt", "invocationId"),
        fields);
    assertEquals(assistantEntryId.toString(), metadata.get("assistantEntryId").stringValue());
    assertEquals(2, metadata.get("callIndex").intValue());
    assertEquals("SUCCEEDED", metadata.get("status").stringValue());
    assertTrue(metadata.get("reason").isNull());
    assertTrue(metadata.get("inputReceipt").isNull());
    assertEquals(invocationId.toString(), metadata.get("invocationId").stringValue());
  }

  @Test
  void roundTripsSyntheticToolResultAndNullableSettings() {
    EntryPayload tool =
        new MessagePayload(
            toolMessage("call-1"),
            null,
            new ToolResultMetadata(
                null, id(2L), 1, ToolResultStatus.UNKNOWN, ToolResultReason.HISTORY_CUT, null));
    EntryPayload root = new RootPayload(settings());
    EntryPayload completedEnd = new TurnEndPayload(id(7L), TurnEndOutcome.COMPLETED, false, null);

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

  /** 模型调用失败随错误保存诊断信息；没有诊断信息的错误只写 code 与 message。 */
  @Test
  void roundTripsAssistantErrorWithAndWithoutFailureMetadata() {
    ModelFailureMetadata metadata = new ModelFailureMetadata("openai", "model-1", false, 120_000L);
    EntryPayload withMetadata =
        new AssistantErrorPayload(new AssistantError("TRANSIENT", "HTTP 503", metadata), null);
    assertEquals(withMetadata, CODEC.decode(withMetadata.type(), CODEC.encode(withMetadata)));

    EntryPayload withoutMetadata =
        new AssistantErrorPayload(new AssistantError("TRANSIENT", "HTTP 503"), null);
    String encoded = CODEC.encode(withoutMetadata);
    assertEquals(
        "{\"error\":{\"code\":\"TRANSIENT\",\"message\":\"HTTP 503\"},\"attempt\":null}", encoded);
    assertEquals(withoutMetadata, CODEC.decode(EntryType.ASSISTANT_ERROR, encoded));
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
            ModelSelection.model(22L, "high"),
            Instant.parse("2026-01-01T00:00:05Z"),
            "priority",
            "high",
            null);
    MessagePayload payload = new MessagePayload(assistant("answer"), metadata, null);

    MessagePayload decoded =
        (MessagePayload) CODEC.decode(EntryType.MESSAGE, CODEC.encode(payload));

    assertEquals(metadata, decoded.assistantMetadata());
  }

  @Test
  void rejectsAliasedCacheWriteTtl() {
    for (var buckets : List.of(Map.of(300L, 3L, 3600L, 2L), Map.of(300L, 5L))) {
      var usage = new ModelUsage(1, 1, 0, 5, buckets, 0L, 7L);
      var metadata = new AssistantMessageMetadata(GenerationStopReason.COMPLETE, usage);
      var payload = new MessagePayload(assistant("answer"), metadata, null);
      ObjectNode node = CODEC.encodeNode(payload);
      assertEquals(payload, CODEC.decode(EntryType.MESSAGE, node.toString()));
      // 覆盖后总数仍守恒，不能依赖 ModelUsage 的求和检查。
      ((ObjectNode) node.at("/assistantMetadata/usage/cacheWriteByTtl"))
          .put("0300", buckets.get(300L));
      assertThrows(
          IllegalArgumentException.class, () -> CODEC.decode(EntryType.MESSAGE, node.toString()));
    }
  }

  @Test
  void rejectsUnknownAssistantMetadataField() {
    MessagePayload payload =
        new MessagePayload(assistant("answer"), metadata(GenerationStopReason.COMPLETE), null);
    String invalid =
        CODEC
            .encode(payload)
            .replace("\"assistantMetadata\":{", "\"assistantMetadata\":{\"unexpected\":true,");
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.MESSAGE, invalid));
  }

  /** 测试意图：人工输入回执随结果迁入 Entry 元数据后必须可无损往返，并作为 runtime 元数据显式编码（不写进业务 details）。 */
  @Test
  void roundTripsAnsweredToolResultReceiptInsideMetadata() {
    ToolResultMetadata metadata =
        new ToolResultMetadata(
            TestIds.id(31L),
            TestIds.id(7L),
            0,
            ToolResultStatus.SUCCEEDED,
            null,
            new ToolInputReceipt(
                TestIds.key(21L), TestIds.id(77L), Instant.parse("2026-09-27T00:00:00Z")));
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
            "\"inputReceipt\":{\"submissionId\":\"00000000-0000-0000-0000-000000000015\",\"actorId\":\"77\""));
    assertTrue(encoded.contains("\"invocationId\":\"31\""));
    assertEquals(payload, CODEC.decode(EntryType.MESSAGE, encoded));
    for (String invalid : List.of("77", "\"077\"", "\"0\"", "\"9223372036854775808\"")) {
      String malformed = encoded.replace("\"actorId\":\"77\"", "\"actorId\":" + invalid);
      assertThrows(
          IllegalArgumentException.class, () -> CODEC.decode(EntryType.MESSAGE, malformed));
    }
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
                TestIds.id(41L), TestIds.id(7L), 0, ToolResultStatus.SUCCEEDED, null, null));
    assertEquals(withoutReceipt, CODEC.decode(EntryType.MESSAGE, CODEC.encode(withoutReceipt)));
    assertTrue(CODEC.encode(withoutReceipt).contains("\"inputReceipt\":null"));
  }

  /** 测试意图：真实 ToolResult 的工具名称只由 tool_result 内容编码，并与 metadata 一起往返。 */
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
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolResultMetadata metadata =
        new ToolResultMetadata(
            TestIds.id(41L), TestIds.id(7L), 0, ToolResultStatus.SUCCEEDED, null, null);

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
    assertEquals(
        binding.descriptor().name(),
        ((ToolResultMessageContent) decoded.message().contents().getFirst()).toolName());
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
        "{\"settings\":{\"agentId\":\""
            + CODING_AGENT_ID_JSON
            + "\",\"execution\":{"
            + "\"driver\":\"fake\",\"settings\":{}}"
            + "}}",
        CODEC.encode(new RootPayload(settings())));
    assertEquals(
        "{\"reason\":\"INPUT\",\"settings\":{\"agentId\":\""
            + CODING_AGENT_ID_JSON
            + "\",\"execution\":{\"driver\":\"fake\",\"settings\":{}}},"
            + "\"ownerThreadId\":\""
            + OWNER_THREAD_ID
            + "\"}",
        CODEC.encode(new TurnStartPayload(TurnStartReason.INPUT, settings(), OWNER_THREAD_ID)));
    assertEquals(
        "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"sys\"}]}}",
        CODEC.encode(new CustomMessagePayload(user("sys"))));
    assertEquals(
        "{\"turnStartEntryId\":\""
            + ID_7
            + "\",\"outcome\":\"COMPLETED\",\"continueModel\":true,"
            + "\"reason\":null}",
        CODEC.encode(new TurnEndPayload(id(7L), TurnEndOutcome.COMPLETED, true, null)));
    assertEquals(
        "{\"reason\":\"USER_STOP\",\"ownerThreadId\":\"" + OWNER_THREAD_ID + "\"}",
        CODEC.encode(new StopPayload(TurnEndReason.USER_STOP, OWNER_THREAD_ID)));
    assertEquals(
        EntryType.STOP, new StopPayload(TurnEndReason.ACCESS_REVOKED, OWNER_THREAD_ID).type());
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.STOP, "{\"reason\":\"HISTORY_CUT\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.STOP, "{\"reason\":\"USER_STOP\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.STOP, "{\"reason\":\"USER_STOP\",\"closeRequestId\":null}"));
    assertEquals(
        "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"hi\"}]},"
            + "\"assistantMetadata\":null,\"toolResultMetadata\":null}",
        CODEC.encode(new MessagePayload(user("hi"), null, null)));
    assertEquals(
        "{\"attempt\":{\"attempt\":1,\"sequence\":7,\"text\":\"partial\",\"thinking\":\"\"},"
            + "\"model\":{\"modelRef\":\"21\",\"variant\":\"v1\"},"
            + "\"requestedAt\":null,"
            + "\"error\":{\"code\":\"TRANSIENT\",\"message\":\"down\"},"
            + "\"retryAt\":\"2026-01-01T00:00:02Z\"}",
        CODEC.encode(
            new ModelAttemptFailurePayload(
                new ModelAttemptSnapshot(1, 7, "partial", ""),
                ModelSelection.model(21L, "v1"),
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
  void turnStartStoresStableIdentityReferenceAndResolvesSnapshot() {
    TurnIdentity identity =
        new TurnIdentity(
            id(3L),
            id(4L),
            TestIds.id(999L),
            new TurnIdentity.AgentRef(CODING_AGENT_ID, id(5L), "fake"),
            new TurnIdentity.Placement(id(6L), TestIds.id(998L), "/work"),
            List.of(),
            11L);
    TurnStartPayload payload =
        TurnStartPayload.execution(TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, identity);

    String encoded = CODEC.encode(payload);
    assertTrue(encoded.contains("\"identity\":\"" + identity.controlId() + "\""));
    assertFalse(encoded.contains("spaceId"));
    assertFalse(encoded.contains("delegationPath"));
    Function<Long, TurnIdentity> resolver = Map.of(identity.controlId(), identity)::get;
    assertEquals(payload, CODEC.decode(EntryType.TURN_START, encoded, resolver));
    assertEquals(
        payload,
        CODEC.decodeNode(
            EntryType.TURN_START,
            JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, encoded),
            resolver));

    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.TURN_START, encoded));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.TURN_START, encoded, reference -> null));
    var extraNode = CODEC.encodeNode(payload);
    extraNode.putNull("unexpected");
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decodeNode(EntryType.TURN_START, extraNode, resolver));
  }

  @Test
  void nativeLaunchAndTerminalRoundTripIdentityReferencesAndInputs() {
    var identity =
        new TurnIdentity(
            id(3L),
            id(4L),
            TestIds.id(999L),
            new TurnIdentity.AgentRef(CODING_AGENT_ID, id(5L), "local"),
            new TurnIdentity.Placement(id(6L), TestIds.id(998L), "/work"),
            List.of(),
            11L);
    Function<Long, TurnIdentity> resolver = Map.of(identity.controlId(), identity)::get;
    var user = AgentMessage.user("native input");
    var launch = new NativeLaunchPayload(identity, settings(), OWNER_THREAD_ID, List.of(user));
    String launchJson = CODEC.encode(launch);
    assertTrue(launchJson.contains("\"identity\":\"" + identity.controlId() + "\""));
    assertFalse(launchJson.contains("spaceId"));
    assertEquals(launch, CODEC.decode(EntryType.NATIVE_LAUNCH, launchJson, resolver));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.NATIVE_LAUNCH, launchJson));

    var failed =
        new NativeTerminalPayload(
            identity,
            OWNER_THREAD_ID,
            NativeTerminalStatus.FAILED,
            new AssistantError("SESSION_OPEN_FAILED", "not signed in"),
            List.of(user));
    assertEquals(failed, CODEC.decode(EntryType.NATIVE_TERMINAL, CODEC.encode(failed), resolver));
    var cancelled =
        new NativeTerminalPayload(
            identity, OWNER_THREAD_ID, NativeTerminalStatus.CANCELLED, null, List.of(user));
    assertEquals(
        cancelled, CODEC.decode(EntryType.NATIVE_TERMINAL, CODEC.encode(cancelled), resolver));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeTerminalPayload(
                identity, OWNER_THREAD_ID, NativeTerminalStatus.FAILED, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeTerminalPayload(
                identity,
                OWNER_THREAD_ID,
                NativeTerminalStatus.SUCCEEDED,
                new AssistantError("E", "m")));
    var notification =
        NativeLaunchPayload.execution(identity, settings(), OWNER_THREAD_ID, List.of());
    ObjectNode node = CODEC.encodeNode(notification);
    assertEquals(notification, CODEC.decodeNode(EntryType.NATIVE_LAUNCH, node, resolver));
    ((ObjectNode) node.get("settings")).put("agentId", ID_2);
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decodeNode(EntryType.NATIVE_LAUNCH, node, resolver));

    var sharedLaunch =
        new NativeLaunchPayload(null, launch.settings(), OWNER_THREAD_ID, List.of(user));
    String sharedLaunchJson = CODEC.encode(sharedLaunch);
    assertFalse(sharedLaunchJson.contains("\"identity\""));
    assertEquals(sharedLaunch, CODEC.decode(EntryType.NATIVE_LAUNCH, sharedLaunchJson));
    var sharedTerminal =
        new NativeTerminalPayload(
            null, OWNER_THREAD_ID, NativeTerminalStatus.CANCELLED, null, List.of(user));
    assertEquals(
        sharedTerminal, CODEC.decode(EntryType.NATIVE_TERMINAL, CODEC.encode(sharedTerminal)));
  }

  /** identity 只接受 规范正十进制字符串引用；旧整包对象、错误类型与非规范十进制 一律拒绝。 */
  @Test
  void turnStartRejectsLegacyOrMalformedIdentityReferences() {
    var identity =
        new TurnIdentity(
            id(3L),
            id(4L),
            TestIds.id(999L),
            new TurnIdentity.AgentRef(CODING_AGENT_ID, id(5L), "fake"),
            new TurnIdentity.Placement(id(6L), TestIds.id(998L), "/work"),
            List.of(),
            11L);
    ObjectNode encoded =
        CODEC.encodeNode(
            new TurnStartPayload(TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, identity));
    Map<Long, TurnIdentity> snapshots = Map.of(identity.controlId(), identity);
    for (ObjectNode value :
        List.of(
            withIdentityValue(encoded, HarnessJson.STRICT_DECIMAL.valueToTree(identity)),
            withIdentityValue(encoded, JsonNodeFactory.instance.textNode("not-a-uuid")),
            withIdentityValue(
                encoded, JsonNodeFactory.instance.textNode("0" + identity.controlId())),
            withIdentityValue(encoded, JsonNodeFactory.instance.numberNode(1)))) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CODEC.decodeNode(EntryType.TURN_START, value, snapshots::get));
    }
  }

  private static ObjectNode withIdentityValue(ObjectNode source, JsonNode value) {
    ObjectNode copy = source.deepCopy();
    copy.set("identity", value);
    return copy;
  }

  @Test
  void turnStartRejectsSettingsThatDoNotMatchIdentityAgent() {
    TurnIdentity identity =
        new TurnIdentity(
            id(3L),
            id(4L),
            TestIds.id(999L),
            new TurnIdentity.AgentRef(id(99L), id(5L), "fake"),
            null,
            List.of(),
            11L);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TurnStartPayload.execution(
                TurnStartReason.INPUT, settings(), OWNER_THREAD_ID, identity));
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
  void roundTripsCompactionStartMetadataOnCompactionStart() {
    // A completed compaction freezes its trigger and branch identities on non-Turn
    // COMPACTION_START.
    CompactionStart start =
        new CompactionStart(
            CompactionMode.SUMMARY, CompactionTrigger.THRESHOLD, id(50L), id(3L), id(2L));
    CompactionStartPayload payload =
        new CompactionStartPayload(start, settings(), OWNER_THREAD_ID, null);

    assertEquals(payload, CODEC.decode(EntryType.COMPACTION_START, CODEC.encode(payload)));
    assertEquals(payload, CODEC.decodeNode(EntryType.COMPACTION_START, CODEC.encodeNode(payload)));

    // pending compaction start（run group 全 null）往返
    CompactionStart pending = CompactionStart.pending(CompactionTrigger.THRESHOLD, id(4L));
    CompactionStartPayload pendingPayload =
        new CompactionStartPayload(pending, settings(), OWNER_THREAD_ID, null);

    assertEquals(
        pendingPayload, CODEC.decode(EntryType.COMPACTION_START, CODEC.encode(pendingPayload)));
    assertEquals(
        pendingPayload,
        CODEC.decodeNode(EntryType.COMPACTION_START, CODEC.encodeNode(pendingPayload)));

    CompactionStart nativeRequest = CompactionStart.nativeRequest();
    CompactionStartPayload nativePayload =
        new CompactionStartPayload(nativeRequest, settings(), OWNER_THREAD_ID, null);
    assertEquals(
        nativePayload, CODEC.decode(EntryType.COMPACTION_START, CODEC.encode(nativePayload)));
    assertEquals(
        nativePayload,
        CODEC.decodeNode(EntryType.COMPACTION_START, CODEC.encodeNode(nativePayload)));
    assertTrue(CODEC.encode(nativePayload).contains("\"mode\":\"NATIVE\""));
  }

  @Test
  void compactionEndRoundTripsAndTurnStartRejectsLegacyCompactionFields() {
    CompactionEndPayload completed =
        new CompactionEndPayload(id(9L), TurnEndOutcome.COMPLETED, true, null);
    assertEquals(completed, CODEC.decode(EntryType.COMPACTION_END, CODEC.encode(completed)));
    CompactionEndPayload failed =
        new CompactionEndPayload(id(9L), TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED);
    assertEquals(failed, CODEC.decode(EntryType.COMPACTION_END, CODEC.encode(failed)));
    var legacyNode =
        CODEC.encodeNode(new TurnStartPayload(TurnStartReason.INPUT, settings(), OWNER_THREAD_ID));
    legacyNode.put("reason", "COMPACTION");
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decodeNode(EntryType.TURN_START, legacyNode));
    legacyNode.put("reason", "INPUT");
    legacyNode.putNull("compaction");
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decodeNode(EntryType.TURN_START, legacyNode));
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
                "{\"settings\":{\"agentId\":\""
                    + CODING_AGENT_ID_JSON
                    + "\",\"execution\":null},"
                    + "\"settings\":{\"agentId\":\""
                    + CODING_AGENT_ID_JSON
                    + "\",\"execution\":null}}"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{\"settings\":{}} {}"));
  }

  @Test
  void rejectsBranchSettingsWithoutAgentIdOrInvalidFormat() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT, "{\"settings\":{\"agentId\":\"" + CODING_AGENT_ID_JSON + "\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(EntryType.ROOT, "{\"settings\":{\"agentId\":\"a\",\"execution\":null}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.ROOT, "{\"settings\":{\"agentId\":5,\"execution\":null}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.ROOT,
                "{\"settings\":{\"agentId\":\""
                    + CODING_AGENT_ID_JSON
                    + "\",\"execution\":{\"driver\":\"fake\"}}}"));
    assertEquals(
        new RootPayload(new BranchSettings(CODING_AGENT_ID, null)),
        CODEC.decode(
            EntryType.ROOT,
            "{\"settings\":{\"agentId\":\"" + CODING_AGENT_ID_JSON + "\",\"execution\":null}}"));
    assertEquals(
        new RootPayload(settings()),
        CODEC.decode(EntryType.ROOT, CODEC.encode(new RootPayload(settings()))));
  }

  private static void assertInvalidTurnStart(Consumer<ObjectNode> change) {
    var start = new TurnStartPayload(TurnStartReason.INPUT, settings(), OWNER_THREAD_ID);
    ObjectNode node = CODEC.encodeNode(start);
    assertEquals(start, CODEC.decode(EntryType.TURN_START, node.toString()));
    change.accept(node);
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.TURN_START, node.toString()));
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
                "{\"settings\":{\"agentId\":\""
                    + CODING_AGENT_ID_JSON
                    + "\",\"execution\":null,\"unexpected\":null}}"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{}"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "[]"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.ROOT, "{\"settings\":\"x\"}"));
    assertInvalidTurnStart(node -> node.put("reason", 5));
    assertInvalidTurnStart(node -> ((ObjectNode) node.get("settings")).putArray("execution"));
    assertInvalidTurnStart(node -> ((ObjectNode) node.get("settings")).put("agentId", 5));
    assertInvalidTurnStart(
        node -> ((ObjectNode) node.get("settings")).put("unknownField", "../outside"));
    assertInvalidTurnStart(node -> ((ObjectNode) node.get("settings")).put("agentId", " "));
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
                    + "\"assistantMetadata\":null,\"toolResultMetadata\":\"x\"}"));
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
                turnEndWith("{\"turnStartEntryId\":\"" + ID_7 + "\",\"outcome\":\"FOO\",")));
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
                        + ID_7
                        + "\",\"outcome\":\"COMPLETED\","
                        + "\"continueModel\":true,\"reason\":5,")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                turnEndWith(
                    "{\"turnStartEntryId\":\""
                        + ID_7
                        + "\",\"outcome\":\"COMPLETED\","
                        + "\"continueModel\":true,\"reason\":null,\"closeRequestId\":5}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.TURN_END,
                "{\"turnStartEntryId\":\""
                    + ID_7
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
    String toolMessagePrefix =
        "{\"message\":{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"call-1\","
            + "\"toolName\":\"read\",\"rendererKey\":\"read\",\"contents\":[{\"type\":\"text\",\"text\":\"ok\"}],"
            + "\"error\":false,\"detailsJson\":\"{}\"}]},\"assistantMetadata\":null,";
    String realMetadata =
        "{\"assistantEntryId\":\""
            + ID_2
            + "\",\"callIndex\":0,\"status\":\"SUCCEEDED\",\"reason\":null,"
            + "\"inputReceipt\":null,\"invocationId\":\""
            + ID_7
            + "\"}";
    String syntheticMetadata =
        "{\"assistantEntryId\":\""
            + ID_2
            + "\",\"callIndex\":1,\"status\":\"UNKNOWN\",\"reason\":\"HISTORY_CUT\","
            + "\"inputReceipt\":null,\"invocationId\":null}";
    String validReal = toolMessagePrefix + "\"toolResultMetadata\":" + realMetadata + "}";
    String validSynthetic = toolMessagePrefix + "\"toolResultMetadata\":" + syntheticMetadata + "}";

    MessagePayload decodedReal = (MessagePayload) CODEC.decode(EntryType.MESSAGE, validReal);
    assertEquals(ToolResultStatus.SUCCEEDED, decodedReal.toolResultMetadata().status());
    assertFalse(decodedReal.toolResultMetadata().synthetic());
    MessagePayload decodedSynthetic =
        (MessagePayload) CODEC.decode(EntryType.MESSAGE, validSynthetic);
    assertEquals(ToolResultStatus.UNKNOWN, decodedSynthetic.toolResultMetadata().status());
    assertTrue(decodedSynthetic.toolResultMetadata().synthetic());

    String expectedFields =
        "[assistantEntryId, callIndex, status, reason, inputReceipt, invocationId]";
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace(ID_2, "not-a-uuid")
            + "}",
        "toolResultMetadata.assistantEntryId must be a canonical positive decimal: not-a-uuid");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"callIndex\":0", "\"callIndex\":-1")
            + "}",
        "toolResultMetadata.callIndex must be a non-negative integer");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"callIndex\":0", "\"callIndex\":\"0\"")
            + "}",
        "toolResultMetadata.callIndex must be a non-negative integer");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"status\":\"SUCCEEDED\"", "\"status\":\"FOO\"")
            + "}",
        "toolResultMetadata.status must be one of 4 ToolResultStatus values: FOO");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"reason\":null", "\"reason\":5")
            + "}",
        "reason must be text");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"invocationId\":\"" + ID_7 + "\"", "\"invocationId\":123")
            + "}",
        "toolResultMetadata.invocationId must be text or null");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace(ID_7, "not-a-uuid")
            + "}",
        "toolResultMetadata.invocationId must be a canonical positive decimal: not-a-uuid");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace(
                "\"assistantEntryId\":\"" + ID_2 + "\",",
                "\"assistantEntryId\":\"" + ID_2 + "\",\"toolCallId\":\"call-1\",")
            + "}",
        "toolResultMetadata unexpected fields: [assistantEntryId, toolCallId, callIndex, status, "
            + "reason, inputReceipt, invocationId] (expected "
            + expectedFields
            + ")");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + syntheticMetadata.replace(
                "\"status\":\"UNKNOWN\",", "\"status\":\"UNKNOWN\",\"synthetic\":false,")
            + "}",
        "toolResultMetadata unexpected fields: [assistantEntryId, callIndex, status, synthetic, "
            + "reason, inputReceipt, invocationId] (expected "
            + expectedFields
            + ")");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"callIndex\":0,", "")
            + "}",
        "toolResultMetadata unexpected fields: [assistantEntryId, status, reason, "
            + "inputReceipt, invocationId] (expected "
            + expectedFields
            + ")");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + realMetadata.replace("\"invocationId\":\"" + ID_7 + "\"", "\"invocationId\":null")
            + "}",
        "real tool results must carry the originating invocation id");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + syntheticMetadata.replace(
                "\"invocationId\":null", "\"invocationId\":\"" + ID_7 + "\"")
            + "}",
        "synthetic tool results must not carry an invocation id");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + syntheticMetadata.replace("\"status\":\"UNKNOWN\"", "\"status\":\"SUCCEEDED\"")
            + "}",
        "synthetic tool results must be UNKNOWN with HISTORY_CUT reason");
    assertToolResultRejected(
        toolMessagePrefix
            + "\"toolResultMetadata\":"
            + syntheticMetadata.replace(
                "\"inputReceipt\":null",
                "\"inputReceipt\":{\"submissionId\":\""
                    + TestIds.key(7)
                    + "\",\"actorId\":\"77\",\"acceptedAt\":\"2026-09-27T00:00:00Z\"}")
            + "}",
        "synthetic tool results must not carry an input receipt");
    assertToolResultRejected(
        toolMessagePrefix + "\"toolResultMetadata\":[]}",
        "toolResultMetadata must be a JSON object");
  }

  private static void assertToolResultRejected(String json, String expectedMessage) {
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> CODEC.decode(EntryType.MESSAGE, json));
    assertEquals(expectedMessage, error.getMessage());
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
    // 缺少 message
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(EntryType.CUSTOM_MESSAGE, "{}"));
    // message 不是 USER 角色
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"message\":{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"text\",\"text\":\"s\"}]}}"));
    // 未知字段
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                EntryType.CUSTOM_MESSAGE,
                "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"u\"}]},"
                    + "\"extra\":true}"));
    // message 类型错误或 null
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.CUSTOM_MESSAGE, "{\"message\":1}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(EntryType.CUSTOM_MESSAGE, "{\"message\":null}"));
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
   * 测试意图：NOTIFICATION Entry 只保存结构化结果，canonical 字段序固定；JOB_RESULT 携带 job，JOB_WAIT_REMINDER 携带
   * waitReminder。
   */
  @Test
  void roundTripsNotificationPayloadWithStrictFieldOrder() {
    NotificationPayload payload =
        new NotificationPayload(
            TestIds.key(21L),
            NotificationKind.JOB_RESULT,
            TestIds.id(7L),
            new JobReceipt(
                "job",
                JobKind.SUBAGENT,
                JobStatus.COMPLETED,
                "agent",
                null,
                null,
                null,
                null,
                null,
                JobSource.NATIVE),
            null);
    String json = CODEC.encode(payload);
    assertEquals(
        "{\"notificationId\":\"00000000-0000-0000-0000-000000000015\","
            + "\"kind\":\"JOB_RESULT\","
            + "\"sourceThreadId\":\"7\","
            + "\"job\":{\"jobId\":\"job\",\"source\":\"NATIVE\",\"kind\":\"SUBAGENT\",\"status\":\"COMPLETED\",\"title\":\"agent\"}}",
        json);
    assertEquals(payload, CODEC.decode(EntryType.NOTIFICATION, json));
    assertEquals(payload, CODEC.decodeNode(EntryType.NOTIFICATION, CODEC.encodeNode(payload)));
    // 通知类型是受限枚举：JOB_WAIT_REMINDER 精确编码等待时间与直接 Job 列表。
    NotificationPayload budget =
        new NotificationPayload(
            TestIds.key(22L),
            NotificationKind.JOB_WAIT_REMINDER,
            TestIds.id(7L),
            null,
            new JobWaitReminder(
                3, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 5, "Shell job"))));
    String budgetJson = CODEC.encode(budget);
    assertEquals(
        "{\"notificationId\":\"00000000-0000-0000-0000-000000000016\","
            + "\"kind\":\"JOB_WAIT_REMINDER\","
            + "\"sourceThreadId\":\"7\","
            + "\"waitReminder\":{\"elapsedMinutes\":3,\"jobs\":[{\"id\":\"job\",\"kind\":\"SHELL\",\"elapsedMinutes\":5,\"title\":\"Shell job\"}]}}",
        budgetJson);
    assertEquals(budget, CODEC.decode(EntryType.NOTIFICATION, budgetJson));
  }

  /** 测试意图：两种通知各自要求自己的字段、禁止对方的字段；缺失、未知、kind 越界与类型错误都必须严格拒绝。 */
  @Test
  void rejectsNotificationMissingUnknownOrWrongTypedFields() {
    String id21 = "\"notificationId\":\"00000000-0000-0000-0000-000000000015\"";
    String kind = "\"kind\":\"JOB_RESULT\"";
    String id7 = "\"sourceThreadId\":\"7\"";
    String jobValue =
        "{\"jobId\":\"job\",\"source\":\"NATIVE\",\"kind\":\"SUBAGENT\",\"status\":\"COMPLETED\",\"title\":\"t\"}";
    String job = "\"job\":" + jobValue;
    String budgetKind = "\"kind\":\"JOB_WAIT_REMINDER\"";
    String reminder =
        "\"waitReminder\":{\"elapsedMinutes\":3,\"jobs\":[{\"id\":\"job\",\"kind\":\"SHELL\",\"elapsedMinutes\":5}]}";

    for (String json :
        List.of(
            "{" + kind + "," + id7 + "," + job + "}", // 缺 notificationId
            "{" + id21 + "," + id7 + "," + job + "}", // 缺 kind
            "{" + id21 + "," + kind + "," + job + "}", // 缺 sourceThreadId
            "{" + id21 + "," + kind + "," + id7 + "}", // JOB_RESULT 缺 job
            "{" + id21 + "," + kind + "," + id7 + "," + job + ",\"extra\":1}", // 未知字段
            "{" + id21 + "," + budgetKind + "," + id7 + "}", // JOB_WAIT_REMINDER 缺 waitReminder
            "{"
                + id21
                + ","
                + budgetKind
                + ","
                + id7
                + ",\"waitReminder\":{\"elapsedMinutes\":3}}", // JOB_WAIT_REMINDER 缺 jobs
            "{"
                + id21
                + ","
                + budgetKind
                + ","
                + id7
                + ","
                + reminder
                + ","
                + job
                + "}", // JOB_WAIT_REMINDER 禁止 job
            "{" + id21 + "," + kind + "," + id7 + "," + job + "," + reminder
                + "}", // JOB_RESULT 禁止 waitReminder
            "{" + id21 + ",\"kind\":\"BOGUS\"," + id7 + "," + job + "}", // kind 越界
            "{" + id21 + ",\"kind\":\"job_result\"," + id7 + "," + job + "}", // kind 大小写不放松
            "{\"notificationId\":\"not-a-uuid\"," + kind + "," + id7 + "," + job + "}",
            "{" + id21 + "," + kind + ",\"sourceThreadId\":\"not-a-uuid\"," + job + "}",
            "{" + id21 + "," + budgetKind + "," + id7 + ",\"waitReminder\":null}",
            "{"
                + id21
                + ","
                + budgetKind
                + ","
                + id7
                + ",\"waitReminder\":{\"elapsedMinutes\":3,\"jobs\":[]}}",
            "{"
                + id21
                + ","
                + budgetKind
                + ","
                + id7
                + ",\"waitReminder\":{\"elapsedMinutes\":-1,\"jobs\":[{\"id\":\"j\",\"kind\":\"SHELL\",\"elapsedMinutes\":0}]}}")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CODEC.decode(EntryType.NOTIFICATION, json),
          "NOTIFICATION must reject: " + json);
    }
  }

  /** TURN_END 的 requiredPositiveId / nullablePositiveId 只接受 规范正十进制文本：前导零和显式正号都被拒绝。 */
  @Test
  void rejectsNonCanonicalDecimalIdText() {
    for (String nonCanonical : List.of("01", "+10", "0", "-1", "9223372036854775808")) {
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
                          + ID_7
                          + "\",\"outcome\":\"COMPLETED\","
                          + "\"continueModel\":true,\"reason\":null,\"closeRequestId\":\""
                          + nonCanonical
                          + "\"}")));
    }
  }

  private static String rootSettingsWith(String reasonField) {
    return reasonField
        + "\"settings\":{\"agentId\":\""
        + CODING_AGENT_ID_JSON
        + "\",\"execution\":null}";
  }

  private static String turnEndWith(String prefix) {
    return prefix + "\"continueModel\":true,\"reason\":null}";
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
    return new BranchSettings(CODING_AGENT_ID, MODEL);
  }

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
}
