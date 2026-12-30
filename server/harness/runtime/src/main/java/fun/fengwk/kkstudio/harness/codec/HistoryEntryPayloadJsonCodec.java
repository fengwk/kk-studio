package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.object;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.orderedSet;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.readEnum;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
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
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultReason;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * history Entry payload 的严格、确定性 JSON codec：{@link RootPayload} / {@link TurnStartPayload} / {@link
 * MessagePayload} / {@link ModelAttemptFailurePayload} / {@link CustomMessagePayload} / {@link
 * AssistantErrorPayload} / {@link AssistantAbortedPayload} / {@link CompactionPayload} / {@link
 * TurnEndPayload} / {@link SettingsPayload}。直接对应 {@link EntryType}；其它 {@link EntryPayload} 实现显式拒绝。
 *
 * <p>codec 边界拒绝：未知 / 缺失 / 错误类型 / 显式 JSON null（除规定 optional 字段）；trailing token（共享 {@link
 * ObjectMapper} 启用 {@link DeserializationFeature#FAIL_ON_TRAILING_TOKENS}）；duplicate field（启用
 * {@link StreamReadFeature#STRICT_DUPLICATE_DETECTION}）；未知枚举；非 canonical 十进制 ID；非法 {@code
 * environmentId}。字段顺序固定；list 顺序保留。
 *
 * <p>{@code message} 子树委派 {@link AgentMessageJsonCodec}；settings / model / assistant metadata 子树
 * 委派包内 {@link HistoryValueCodecs}。
 */
public final class HistoryEntryPayloadJsonCodec {

  private static final ObjectMapper MAPPER = HarnessJson.STRICT_DECIMAL;

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private static final Set<String> ROOT_FIELDS = orderedSet("settings");
  private static final Set<String> TURN_START_FIELDS =
      orderedSet("reason", "settings", "ownerThreadId");
  private static final Set<String> COMPACTION_START_FIELDS =
      orderedSet("compaction", "settings", "ownerThreadId");
  private static final Set<String> COMPACTION_END_FIELDS =
      orderedSet("compactionStartEntryId", "outcome", "continueModel", "reason");
  private static final Set<String> MESSAGE_FIELDS =
      orderedSet("message", "assistantMetadata", "toolResultMetadata");
  private static final Set<String> MODEL_ATTEMPT_FAILURE_FIELDS =
      orderedSet("attempt", "model", "requestedAt", "error", "retryAt");
  private static final Set<String> NATIVE_COMPACTION_FIELDS =
      orderedSet("trigger", "preTokens", "postTokens", "cumulativeDroppedTokens", "durationMs");
  private static final Set<String> NATIVE_LAUNCH_FIELDS =
      orderedSet("settings", "ownerThreadId", "input");
  private static final Set<String> NATIVE_TERMINAL_FIELDS =
      orderedSet("ownerThreadId", "status", "error", "unansweredInput");
  private static final Set<String> CUSTOM_MESSAGE_FIELDS = orderedSet("message");
  private static final Set<String> ASSISTANT_ERROR_FIELDS = orderedSet("error", "attempt");
  private static final Set<String> ATTEMPT_SNAPSHOT_FIELDS =
      orderedSet("attempt", "sequence", "text", "thinking");
  private static final Set<String> ASSISTANT_ABORTED_FIELDS = orderedSet("message");
  private static final Set<String> COMPACTION_FIELDS =
      orderedSet("summaryText", "assistantMetadata");
  private static final Set<String> SETTINGS_FIELDS = orderedSet("settings", "ownerThreadId");
  private static final Set<String> TURN_END_FIELDS =
      orderedSet("turnStartEntryId", "outcome", "continueModel", "reason");
  private static final Set<String> STOP_FIELDS = orderedSet("reason", "ownerThreadId");
  private static final Set<String> ERROR_FIELDS = orderedSet("code", "message");
  private static final Set<String> ERROR_OPTIONAL_FIELDS = orderedSet("metadata");
  private static final Set<String> FAILURE_METADATA_FIELDS =
      orderedSet("provider", "model", "retryable", "retryAfterMillis");
  private static final Set<String> TOOL_RESULT_METADATA_FIELDS =
      orderedSet(
          "assistantEntryId", "callIndex", "status", "reason", "inputReceipt", "invocationId");

  private static final AgentMessageJsonCodec MESSAGE_CODEC = new AgentMessageJsonCodec();

  public HistoryEntryPayloadJsonCodec() {}

  /** 把 {@link EntryPayload} 编码为 canonical JSON 文本；覆盖全部 sealed payload。 */
  public String encode(EntryPayload payload) {
    Objects.requireNonNull(payload, "payload");
    return JsonCodecSupport.write(
        MAPPER, encodeNode(payload), "cannot encode history entry payload JSON");
  }

  /** 把 {@link EntryPayload} 编码为 deterministic canonical {@link ObjectNode}；String API 委派此方法。 */
  public ObjectNode encodeNode(EntryPayload payload) {
    Objects.requireNonNull(payload, "payload");
    return switch (payload) {
      case RootPayload value -> encodeRoot(value);
      case SystemPayload value -> HistorySystemJsonCodec.encodeSystem(value);
      case TurnStartPayload value -> encodeTurnStart(value);
      case CompactionStartPayload value -> encodeCompactionStart(value);
      case CompactionEndPayload value -> encodeCompactionEnd(value);
      case MessagePayload value -> encodeMessage(value);
      case ModelAttemptFailurePayload value -> encodeModelAttemptFailure(value);
      case NativeCompactionPayload value -> encodeNativeCompaction(value);
      case NativeLaunchPayload value -> encodeNativeLaunch(value);
      case NativeTerminalPayload value -> encodeNativeTerminal(value);
      case CustomMessagePayload value -> encodeCustomMessage(value);
      case AssistantErrorPayload value -> encodeAssistantError(value);
      case AssistantAbortedPayload value -> encodeAssistantAborted(value);
      case CompactionPayload value -> encodeCompaction(value);
      case TurnEndPayload value -> encodeTurnEnd(value);
      case StopPayload value -> encodeStop(value);
      case NotificationPayload value -> encodeNotification(value);
      case SettingsPayload value -> encodeSettings(value);
    };
  }

  /**
   * 把 canonical JSON 文本按指定 {@link EntryType} 解码为对应 payload；任何非法结构抛 {@link
   * IllegalArgumentException}。
   */
  public EntryPayload decode(EntryType type, String json) {
    return decode(type, json, UNRESOLVED_IDENTITY);
  }

  /** 按 {@code identity} 引用数字 ID 通过平台快照解析器恢复内存 {@link TurnIdentity}；缺失快照直接拒绝。 */
  public EntryPayload decode(
      EntryType type, String json, Function<Long, TurnIdentity> identityResolver) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(json, "json");
    Objects.requireNonNull(identityResolver, "identityResolver");
    JsonNode root;
    try {
      root = JsonCodecSupport.readTree(MAPPER, json);
    } catch (JacksonException error) {
      throw new IllegalArgumentException("malformed " + type.name() + " entry payload JSON", error);
    }
    // Jackson 3 空白输入返回 MissingNode（Jackson 2 返回 null），两者都必须判为 malformed。
    if (root == null || root.isMissingNode()) {
      throw new IllegalArgumentException("malformed " + type.name() + " entry payload JSON");
    }
    return decodeNode(type, root, identityResolver);
  }

  /** 从任意 {@link JsonNode} 按 {@link EntryType} 解码 payload。 */
  public EntryPayload decodeNode(EntryType type, JsonNode value) {
    return decodeNode(type, value, UNRESOLVED_IDENTITY);
  }

  /** 从任意 {@link JsonNode} 解码 payload，并用给定解析器按引用恢复 {@code identity}。 */
  public EntryPayload decodeNode(
      EntryType type, JsonNode value, Function<Long, TurnIdentity> identityResolver) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(identityResolver, "identityResolver");
    return switch (type) {
      case ROOT -> decodeRoot(value);
      case SYSTEM -> HistorySystemJsonCodec.decodeSystem(value);
      case TURN_START -> decodeTurnStart(value, identityResolver);
      case COMPACTION_START -> decodeCompactionStart(value, identityResolver);
      case COMPACTION_END -> decodeCompactionEnd(value);
      case MESSAGE -> decodeMessage(value);
      case MODEL_ATTEMPT_FAILURE -> decodeModelAttemptFailure(value);
      case NATIVE_COMPACTION -> decodeNativeCompaction(value);
      case NATIVE_LAUNCH -> decodeNativeLaunch(value, identityResolver);
      case NATIVE_TERMINAL -> decodeNativeTerminal(value, identityResolver);
      case CUSTOM_MESSAGE -> decodeCustomMessage(value);
      case ASSISTANT_ERROR -> decodeAssistantError(value);
      case ASSISTANT_ABORTED -> decodeAssistantAborted(value);
      case COMPACTION -> decodeCompaction(value);
      case TURN_END -> decodeTurnEnd(value);
      case STOP -> decodeStop(value);
      case NOTIFICATION -> decodeNotification(value);
      case SETTINGS -> decodeSettings(value);
    };
  }

  // ---------- 编码器 ----------

  private static ObjectNode encodeRoot(RootPayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("settings", HistoryValueCodecs.encodeBranchSettings(value.settings()));
    return node;
  }

  private static ObjectNode encodeTurnStart(TurnStartPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("reason", value.reason().name());
    node.set("settings", HistoryValueCodecs.encodeBranchSettings(value.settings()));
    node.put("ownerThreadId", value.ownerThreadId().toString());
    if (value.identity() != null) {
      node.put("identity", value.identity().controlId().toString());
    }
    return node;
  }

  private static ObjectNode encodeCompactionStart(CompactionStartPayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("compaction", HistoryCompactionJsonCodec.encodeCompaction(value.compaction()));
    node.set("settings", HistoryValueCodecs.encodeBranchSettings(value.settings()));
    node.put("ownerThreadId", value.ownerThreadId().toString());
    if (value.identity() != null) {
      node.put("identity", value.identity().controlId().toString());
    }
    return node;
  }

  private static ObjectNode encodeCompactionEnd(CompactionEndPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("compactionStartEntryId", value.compactionStartEntryId().toString());
    node.put("outcome", value.outcome().name());
    node.put("continueModel", value.continueModel());
    if (value.reason() == null) {
      node.putNull("reason");
    } else {
      node.put("reason", value.reason().name());
    }
    return node;
  }

  private static ObjectNode encodeNativeLaunch(NativeLaunchPayload value) {
    ObjectNode node = NODES.objectNode();
    if (value.identity() != null) {
      node.put("identity", value.identity().controlId().toString());
    }
    node.set("settings", HistoryValueCodecs.encodeBranchSettings(value.settings()));
    node.put("ownerThreadId", value.ownerThreadId().toString());
    ArrayNode input = node.putArray("input");
    for (AgentMessage message : value.input()) {
      input.add(MESSAGE_CODEC.encodeNode(message));
    }
    return node;
  }

  private static ObjectNode encodeNativeTerminal(NativeTerminalPayload value) {
    ObjectNode node = NODES.objectNode();
    if (value.identity() != null) {
      node.put("identity", value.identity().controlId().toString());
    }
    node.put("ownerThreadId", value.ownerThreadId().toString());
    node.put("status", value.status().name());
    if (value.error() == null) {
      node.putNull("error");
    } else {
      node.set("error", encodeError(value.error()));
    }
    ArrayNode unanswered = node.putArray("unansweredInput");
    for (AgentMessage message : value.unansweredInput()) {
      unanswered.add(MESSAGE_CODEC.encodeNode(message));
    }
    return node;
  }

  private static ObjectNode encodeMessage(MessagePayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("message", MESSAGE_CODEC.encodeNode(value.message()));
    if (value.assistantMetadata() == null) {
      node.putNull("assistantMetadata");
    } else {
      node.set(
          "assistantMetadata",
          HistoryValueCodecs.encodeAssistantMetadata(value.assistantMetadata()));
    }
    if (value.toolResultMetadata() == null) {
      node.putNull("toolResultMetadata");
    } else {
      node.set("toolResultMetadata", encodeToolResultMetadata(value.toolResultMetadata()));
    }
    return node;
  }

  private static ObjectNode encodeModelAttemptFailure(ModelAttemptFailurePayload value) {
    ObjectNode node = NODES.objectNode();
    ModelAttemptSnapshot attempt = value.attempt();
    ObjectNode attemptNode = NODES.objectNode();
    attemptNode.put("attempt", attempt.attempt());
    attemptNode.put("sequence", attempt.sequence());
    attemptNode.put("text", attempt.text());
    attemptNode.put("thinking", attempt.thinking());
    node.set("attempt", attemptNode);
    ObjectNode modelNode = NODES.objectNode();
    modelNode.put("modelRef", value.model().modelRef().toString());
    if (value.model().variant() == null) {
      modelNode.putNull("variant");
    } else {
      modelNode.put("variant", value.model().variant());
    }
    node.set("model", modelNode);
    if (value.requestedAt() != null) {
      node.put("requestedAt", value.requestedAt().toString());
    } else {
      node.putNull("requestedAt");
    }
    node.set("error", encodeError(value.error()));
    node.put("retryAt", value.retryAt().toString());
    return node;
  }

  private static ObjectNode encodeNativeCompaction(NativeCompactionPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("trigger", value.trigger());
    node.put("preTokens", value.preTokens());
    node.put("postTokens", value.postTokens());
    node.put("cumulativeDroppedTokens", value.cumulativeDroppedTokens());
    node.put("durationMs", value.durationMs());
    return node;
  }

  private static ObjectNode encodeCustomMessage(CustomMessagePayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("message", MESSAGE_CODEC.encodeNode(value.message()));
    return node;
  }

  private static ObjectNode encodeAssistantError(AssistantErrorPayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("error", encodeError(value.error()));
    if (value.attempt() == null) {
      node.putNull("attempt");
    } else {
      ObjectNode attempt = NODES.objectNode();
      attempt.put("attempt", value.attempt().attempt());
      attempt.put("sequence", value.attempt().sequence());
      attempt.put("text", value.attempt().text());
      attempt.put("thinking", value.attempt().thinking());
      node.set("attempt", attempt);
    }
    return node;
  }

  private static ObjectNode encodeAssistantAborted(AssistantAbortedPayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("message", MESSAGE_CODEC.encodeNode(value.message()));
    return node;
  }

  private static ObjectNode encodeCompaction(CompactionPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("summaryText", value.summaryText());
    if (value.assistantMetadata() == null) {
      node.putNull("assistantMetadata");
    } else {
      node.set(
          "assistantMetadata",
          HistoryValueCodecs.encodeAssistantMetadata(value.assistantMetadata()));
    }
    return node;
  }

  private static ObjectNode encodeTurnEnd(TurnEndPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("turnStartEntryId", value.turnStartEntryId().toString());
    node.put("outcome", value.outcome().name());
    node.put("continueModel", value.continueModel());
    if (value.reason() == null) {
      node.putNull("reason");
    } else {
      node.put("reason", value.reason().name());
    }
    return node;
  }

  private static ObjectNode encodeStop(StopPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("reason", value.reason().name());
    node.put("ownerThreadId", value.ownerThreadId().toString());
    return node;
  }

  static ObjectNode encodeNotification(NotificationPayload value) {
    ObjectNode node = NODES.objectNode();
    node.put("notificationId", value.notificationId().toString());
    node.put("kind", value.kind().name());
    node.put("sourceThreadId", value.sourceThreadId().toString());
    if (value.job() != null) {
      node.set("job", JobReceiptJsonCodec.encode(value.job()));
    } else {
      JobWaitReminder reminder = value.waitReminder();
      ObjectNode wait = node.putObject("waitReminder");
      wait.put("elapsedMinutes", reminder.elapsedMinutes());
      var jobs = wait.putArray("jobs");
      for (JobWaitReminder.Item item : reminder.jobs()) {
        var job = jobs.addObject();
        job.put("id", item.id());
        job.put("kind", item.kind().name());
        job.put("elapsedMinutes", item.elapsedMinutes());
        if (item.title() != null) {
          job.put("title", item.title());
        }
      }
    }
    return node;
  }

  private static ObjectNode encodeSettings(SettingsPayload value) {
    ObjectNode node = NODES.objectNode();
    node.set("settings", HistoryValueCodecs.encodeBranchSettings(value.settings()));
    node.put("ownerThreadId", value.ownerThreadId().toString());
    return node;
  }

  private static ObjectNode encodeError(AssistantError error) {
    ObjectNode node = NODES.objectNode();
    node.put("code", error.code());
    node.put("message", error.message());
    if (error.metadata() != null) {
      ModelFailureMetadata metadata = error.metadata();
      ObjectNode diagnostic = NODES.objectNode();
      diagnostic.put("provider", metadata.provider());
      diagnostic.put("model", metadata.model());
      diagnostic.put("retryable", metadata.retryable());
      if (metadata.retryAfterMillis() == null) {
        diagnostic.putNull("retryAfterMillis");
      } else {
        diagnostic.put("retryAfterMillis", metadata.retryAfterMillis());
      }
      node.set("metadata", diagnostic);
    }
    return node;
  }

  private static ObjectNode encodeToolResultMetadata(ToolResultMetadata metadata) {
    ObjectNode node = NODES.objectNode();
    node.put("assistantEntryId", metadata.assistantEntryId().toString());
    node.put("callIndex", metadata.callIndex());
    node.put("status", metadata.status().name());
    if (metadata.reason() == null) {
      node.putNull("reason");
    } else {
      node.put("reason", metadata.reason().name());
    }
    if (metadata.inputReceipt() == null) {
      node.putNull("inputReceipt");
    } else {
      node.set("inputReceipt", InvocationValuesJson.JSON.tree(metadata.inputReceipt()));
    }
    if (metadata.invocationId() == null) {
      node.putNull("invocationId");
    } else {
      node.put("invocationId", metadata.invocationId().toString());
    }
    return node;
  }

  // ---------- 解码器 ----------

  private static RootPayload decodeRoot(JsonNode value) {
    ObjectNode node = object(value, "ROOT");
    JsonCodecSupport.requireFields(node, ROOT_FIELDS, "ROOT");
    return new RootPayload(
        HistoryValueCodecs.decodeBranchSettings(node.get("settings"), "ROOT.settings"));
  }

  private static final Function<Long, TurnIdentity> UNRESOLVED_IDENTITY =
      id -> {
        throw new IllegalArgumentException(
            "turn identity reference " + id + " requires platform snapshot resolution");
      };

  static TurnIdentity resolveIdentity(
      JsonNode node, String context, Function<Long, TurnIdentity> identityResolver) {
    if (node == null || !node.isString()) {
      throw new IllegalArgumentException(
          context + " must be a canonical positive decimal reference string");
    }
    Long reference = DecimalLongs.parsePositive(node.stringValue(), context);
    TurnIdentity resolved = identityResolver.apply(reference);
    if (resolved == null) {
      throw new IllegalArgumentException(context + " snapshot " + reference + " does not exist");
    }
    if (!reference.equals(resolved.controlId())) {
      throw new IllegalArgumentException(context + " snapshot control target mismatch");
    }
    return resolved;
  }

  private static TurnStartPayload decodeTurnStart(
      JsonNode value, Function<Long, TurnIdentity> identityResolver) {
    ObjectNode node = object(value, "TURN_START");
    JsonCodecSupport.requireFields(node, TURN_START_FIELDS, Set.of("identity"), "TURN_START");
    return new TurnStartPayload(
        readEnum(TurnStartReason.class, JsonCodecSupport.text(node, "reason"), "TURN_START.reason"),
        HistoryValueCodecs.decodeBranchSettings(node.get("settings"), "TURN_START.settings"),
        HistoryValueCodecs.requiredPositiveId(node, "ownerThreadId", "TURN_START"),
        node.has("identity")
            ? resolveIdentity(node.get("identity"), "TURN_START.identity", identityResolver)
            : null);
  }

  private static CompactionStartPayload decodeCompactionStart(
      JsonNode value, Function<Long, TurnIdentity> identityResolver) {
    ObjectNode node = object(value, "COMPACTION_START");
    JsonCodecSupport.requireFields(
        node, COMPACTION_START_FIELDS, Set.of("identity"), "COMPACTION_START");
    return new CompactionStartPayload(
        HistoryCompactionJsonCodec.decodeCompaction(node.get("compaction")),
        HistoryValueCodecs.decodeBranchSettings(node.get("settings"), "COMPACTION_START.settings"),
        HistoryValueCodecs.requiredPositiveId(node, "ownerThreadId", "COMPACTION_START"),
        node.has("identity")
            ? resolveIdentity(node.get("identity"), "COMPACTION_START.identity", identityResolver)
            : null);
  }

  private static CompactionEndPayload decodeCompactionEnd(JsonNode value) {
    ObjectNode node = object(value, "COMPACTION_END");
    JsonCodecSupport.requireFields(node, COMPACTION_END_FIELDS, "COMPACTION_END");
    JsonNode reason = node.get("reason");
    return new CompactionEndPayload(
        HistoryValueCodecs.requiredPositiveId(node, "compactionStartEntryId", "COMPACTION_END"),
        readEnum(
            TurnEndOutcome.class, JsonCodecSupport.text(node, "outcome"), "COMPACTION_END.outcome"),
        JsonCodecSupport.requiredBoolean(node, "continueModel", "COMPACTION_END"),
        reason.isNull()
            ? null
            : readEnum(
                TurnEndReason.class,
                JsonCodecSupport.text(node, "reason"),
                "COMPACTION_END.reason"));
  }

  private static MessagePayload decodeMessage(JsonNode value) {
    ObjectNode node = object(value, "MESSAGE");
    JsonCodecSupport.requireFields(node, MESSAGE_FIELDS, "MESSAGE");
    AgentMessage message = MESSAGE_CODEC.decodeNode(node.get("message"));
    JsonNode assistantMetadata = node.get("assistantMetadata");
    AssistantMessageMetadata metadata =
        assistantMetadata.isNull()
            ? null
            : HistoryValueCodecs.decodeAssistantMetadata(assistantMetadata);
    JsonNode toolResultMetadata = node.get("toolResultMetadata");
    ToolResultMetadata toolResult =
        toolResultMetadata.isNull() ? null : decodeToolResultMetadata(toolResultMetadata);
    return new MessagePayload(message, metadata, toolResult);
  }

  private static CustomMessagePayload decodeCustomMessage(JsonNode value) {
    ObjectNode node = object(value, "CUSTOM_MESSAGE");
    JsonCodecSupport.requireFields(node, CUSTOM_MESSAGE_FIELDS, "CUSTOM_MESSAGE");
    return new CustomMessagePayload(MESSAGE_CODEC.decodeNode(node.get("message")));
  }

  private static ModelAttemptFailurePayload decodeModelAttemptFailure(JsonNode value) {
    ObjectNode node = object(value, "MODEL_ATTEMPT_FAILURE");
    JsonCodecSupport.requireFields(node, MODEL_ATTEMPT_FAILURE_FIELDS, "MODEL_ATTEMPT_FAILURE");
    ObjectNode attemptNode = object(node.get("attempt"), "MODEL_ATTEMPT_FAILURE.attempt");
    JsonCodecSupport.requireFields(
        attemptNode, ATTEMPT_SNAPSHOT_FIELDS, "MODEL_ATTEMPT_FAILURE.attempt");
    ModelAttemptSnapshot attempt =
        new ModelAttemptSnapshot(
            JsonCodecSupport.requiredPositiveInt(
                attemptNode, "attempt", "MODEL_ATTEMPT_FAILURE.attempt"),
            JsonCodecSupport.requiredNonNegativeLong(
                attemptNode, "sequence", "MODEL_ATTEMPT_FAILURE.attempt"),
            JsonCodecSupport.text(attemptNode, "text"),
            JsonCodecSupport.text(attemptNode, "thinking"));
    ObjectNode modelNode = object(node.get("model"), "MODEL_ATTEMPT_FAILURE.model");
    JsonCodecSupport.requireFields(
        modelNode, orderedSet("modelRef", "variant"), "MODEL_ATTEMPT_FAILURE.model");
    ModelSelection model =
        ModelSelection.model(
            HistoryValueCodecs.requiredPositiveId(
                modelNode, "modelRef", "MODEL_ATTEMPT_FAILURE.model"),
            modelNode.get("variant").isNull() ? null : JsonCodecSupport.text(modelNode, "variant"));
    Instant requestedAt =
        node.get("requestedAt").isNull()
            ? null
            : parseInstant(node, "requestedAt", "MODEL_ATTEMPT_FAILURE.requestedAt");
    Instant retryAt = parseInstant(node, "retryAt", "MODEL_ATTEMPT_FAILURE.retryAt");
    return new ModelAttemptFailurePayload(
        attempt, model, requestedAt, decodeError(node.get("error")), retryAt);
  }

  private static NativeLaunchPayload decodeNativeLaunch(
      JsonNode value, Function<Long, TurnIdentity> identityResolver) {
    ObjectNode node = object(value, "NATIVE_LAUNCH");
    JsonCodecSupport.requireFields(node, NATIVE_LAUNCH_FIELDS, Set.of("identity"), "NATIVE_LAUNCH");
    JsonNode inputNode = node.get("input");
    if (inputNode == null || !inputNode.isArray()) {
      throw new IllegalArgumentException("NATIVE_LAUNCH.input must be an array");
    }
    List<AgentMessage> input = new ArrayList<>();
    for (JsonNode message : inputNode) {
      input.add(MESSAGE_CODEC.decodeNode(message));
    }
    return new NativeLaunchPayload(
        node.has("identity")
            ? resolveIdentity(node.get("identity"), "NATIVE_LAUNCH.identity", identityResolver)
            : null,
        HistoryValueCodecs.decodeBranchSettings(node.get("settings"), "NATIVE_LAUNCH.settings"),
        HistoryValueCodecs.requiredPositiveId(node, "ownerThreadId", "NATIVE_LAUNCH"),
        input);
  }

  private static NativeTerminalPayload decodeNativeTerminal(
      JsonNode value, Function<Long, TurnIdentity> identityResolver) {
    ObjectNode node = object(value, "NATIVE_TERMINAL");
    JsonCodecSupport.requireFields(
        node, NATIVE_TERMINAL_FIELDS, Set.of("identity"), "NATIVE_TERMINAL");
    JsonNode error = node.get("error");
    JsonNode unansweredNode = node.get("unansweredInput");
    if (unansweredNode == null || !unansweredNode.isArray()) {
      throw new IllegalArgumentException("NATIVE_TERMINAL.unansweredInput must be an array");
    }
    List<AgentMessage> unanswered = new ArrayList<>();
    for (JsonNode message : unansweredNode) {
      unanswered.add(MESSAGE_CODEC.decodeNode(message));
    }
    return new NativeTerminalPayload(
        node.has("identity")
            ? resolveIdentity(node.get("identity"), "NATIVE_TERMINAL.identity", identityResolver)
            : null,
        HistoryValueCodecs.requiredPositiveId(node, "ownerThreadId", "NATIVE_TERMINAL"),
        readEnum(
            NativeTerminalStatus.class,
            JsonCodecSupport.text(node, "status"),
            "NATIVE_TERMINAL.status"),
        error == null || error.isNull() ? null : decodeError(error),
        unanswered);
  }

  private static NativeCompactionPayload decodeNativeCompaction(JsonNode value) {
    ObjectNode node = object(value, "NATIVE_COMPACTION");
    JsonCodecSupport.requireFields(node, NATIVE_COMPACTION_FIELDS, "NATIVE_COMPACTION");
    return new NativeCompactionPayload(
        JsonCodecSupport.text(node, "trigger"),
        nativeCount(node, "preTokens"),
        nativeCount(node, "postTokens"),
        nativeCount(node, "cumulativeDroppedTokens"),
        nativeCount(node, "durationMs"));
  }

  private static Long nativeCount(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value.isNull()) {
      return null;
    }
    if (!value.isIntegralNumber() || !value.canConvertToLong()) {
      throw new IllegalArgumentException("invalid native compaction count: " + field);
    }
    return value.longValue();
  }

  private static Instant parseInstant(ObjectNode node, String field, String context) {
    try {
      return Instant.parse(JsonCodecSupport.text(node, field));
    } catch (RuntimeException error) {
      throw new IllegalArgumentException(context + " must be an ISO-8601 instant", error);
    }
  }

  private static AssistantErrorPayload decodeAssistantError(JsonNode value) {
    ObjectNode node = object(value, "ASSISTANT_ERROR");
    JsonCodecSupport.requireFields(node, ASSISTANT_ERROR_FIELDS, "ASSISTANT_ERROR");
    JsonNode attempt = node.get("attempt");
    ModelAttemptSnapshot snapshot = null;
    if (!attempt.isNull()) {
      ObjectNode snapshotNode = object(attempt, "ASSISTANT_ERROR.attempt");
      JsonCodecSupport.requireFields(
          snapshotNode, ATTEMPT_SNAPSHOT_FIELDS, "ASSISTANT_ERROR.attempt");
      snapshot =
          new ModelAttemptSnapshot(
              JsonCodecSupport.requiredPositiveInt(
                  snapshotNode, "attempt", "ASSISTANT_ERROR.attempt"),
              JsonCodecSupport.requiredNonNegativeLong(
                  snapshotNode, "sequence", "ASSISTANT_ERROR.attempt"),
              JsonCodecSupport.text(snapshotNode, "text"),
              JsonCodecSupport.text(snapshotNode, "thinking"));
    }
    return new AssistantErrorPayload(decodeError(node.get("error")), snapshot);
  }

  private static AssistantAbortedPayload decodeAssistantAborted(JsonNode value) {
    ObjectNode node = object(value, "ASSISTANT_ABORTED");
    JsonCodecSupport.requireFields(node, ASSISTANT_ABORTED_FIELDS, "ASSISTANT_ABORTED");
    return new AssistantAbortedPayload(MESSAGE_CODEC.decodeNode(node.get("message")));
  }

  private static CompactionPayload decodeCompaction(JsonNode value) {
    ObjectNode node = object(value, "COMPACTION");
    JsonCodecSupport.requireFields(node, COMPACTION_FIELDS, "COMPACTION");
    JsonNode assistantMetadata = node.get("assistantMetadata");
    AssistantMessageMetadata metadata =
        assistantMetadata.isNull()
            ? null
            : HistoryValueCodecs.decodeAssistantMetadata(assistantMetadata);
    return new CompactionPayload(JsonCodecSupport.text(node, "summaryText"), metadata);
  }

  private static TurnEndPayload decodeTurnEnd(JsonNode value) {
    ObjectNode node = object(value, "TURN_END");
    JsonCodecSupport.requireFields(node, TURN_END_FIELDS, "TURN_END");
    return new TurnEndPayload(
        HistoryValueCodecs.requiredPositiveId(node, "turnStartEntryId", "TURN_END"),
        readEnum(TurnEndOutcome.class, JsonCodecSupport.text(node, "outcome"), "TURN_END.outcome"),
        JsonCodecSupport.requiredBoolean(node, "continueModel", "TURN_END"),
        HistoryValueCodecs.nullableEnum(TurnEndReason.class, node, "reason", "TURN_END.reason"));
  }

  private static StopPayload decodeStop(JsonNode value) {
    ObjectNode node = object(value, "STOP");
    JsonCodecSupport.requireFields(node, STOP_FIELDS, "STOP");
    return new StopPayload(
        readEnum(TurnEndReason.class, JsonCodecSupport.text(node, "reason"), "STOP.reason"),
        HistoryValueCodecs.requiredPositiveId(node, "ownerThreadId", "STOP"));
  }

  static NotificationPayload decodeNotification(JsonNode value) {
    ObjectNode node = object(value, "NOTIFICATION");
    JsonNode kindNode = node.get("kind");
    if (kindNode == null || !kindNode.isString()) {
      throw new IllegalArgumentException("NOTIFICATION.kind must be a notification kind");
    }
    NotificationKind kind =
        readEnum(NotificationKind.class, kindNode.stringValue(), "NOTIFICATION.kind");
    if (kind == NotificationKind.JOB_RESULT) {
      JsonCodecSupport.requireFields(
          node, orderedSet("notificationId", "kind", "sourceThreadId", "job"), "NOTIFICATION");
    } else {
      JsonCodecSupport.requireFields(
          node,
          orderedSet("notificationId", "kind", "sourceThreadId", "waitReminder"),
          "NOTIFICATION");
    }
    return new NotificationPayload(
        AgentMessageContentJsonCodec.canonicalUuid(node, "notificationId", "NOTIFICATION"),
        kind,
        HistoryValueCodecs.requiredPositiveId(node, "sourceThreadId", "NOTIFICATION"),
        kind == NotificationKind.JOB_RESULT ? JobReceiptJsonCodec.decode(node.get("job")) : null,
        kind == NotificationKind.JOB_WAIT_REMINDER
            ? decodeWaitReminder(node.get("waitReminder"))
            : null);
  }

  private static JobWaitReminder decodeWaitReminder(JsonNode value) {
    String context = "NOTIFICATION.waitReminder";
    ObjectNode node = object(value, context);
    JsonCodecSupport.requireFields(node, orderedSet("elapsedMinutes", "jobs"), context);
    var items = node.get("jobs");
    if (!items.isArray()) {
      throw new IllegalArgumentException(context + ".jobs must be an array");
    }
    List<JobWaitReminder.Item> jobs = new ArrayList<>();
    for (JsonNode item : items) {
      ObjectNode job = object(item, context + ".jobs");
      JsonCodecSupport.requireFields(
          job, orderedSet("id", "kind", "elapsedMinutes"), orderedSet("title"), context);
      jobs.add(
          new JobWaitReminder.Item(
              JsonCodecSupport.text(job, "id"),
              readEnum(JobKind.class, JsonCodecSupport.text(job, "kind"), context + ".jobs.kind"),
              JsonCodecSupport.requiredNonNegativeLong(job, "elapsedMinutes", context),
              JsonCodecSupport.nullableText(job, "title", context)));
    }
    return new JobWaitReminder(
        JsonCodecSupport.requiredNonNegativeLong(node, "elapsedMinutes", context), jobs);
  }

  private static SettingsPayload decodeSettings(JsonNode value) {
    ObjectNode node = object(value, "SETTINGS");
    JsonCodecSupport.requireFields(node, SETTINGS_FIELDS, "SETTINGS");
    return new SettingsPayload(
        HistoryValueCodecs.decodeBranchSettings(node.get("settings"), "SETTINGS.settings"),
        HistoryValueCodecs.requiredPositiveId(node, "ownerThreadId", "SETTINGS"));
  }

  private static AssistantError decodeError(JsonNode value) {
    ObjectNode node = object(value, "ASSISTANT_ERROR.error");
    JsonCodecSupport.requireFields(
        node, ERROR_FIELDS, ERROR_OPTIONAL_FIELDS, "ASSISTANT_ERROR.error");
    return new AssistantError(
        JsonCodecSupport.text(node, "code"),
        JsonCodecSupport.text(node, "message"),
        node.has("metadata") && !node.get("metadata").isNull()
            ? decodeFailureMetadata(node.get("metadata"))
            : null);
  }

  private static ModelFailureMetadata decodeFailureMetadata(JsonNode value) {
    ObjectNode node = object(value, "ASSISTANT_ERROR.error.metadata");
    JsonCodecSupport.requireFields(node, FAILURE_METADATA_FIELDS, "ASSISTANT_ERROR.error.metadata");
    return HarnessJson.STRICT.treeToValue(node, ModelFailureMetadata.class);
  }

  private static ToolResultMetadata decodeToolResultMetadata(JsonNode value) {
    ObjectNode node = object(value, "toolResultMetadata");
    JsonCodecSupport.requireFields(node, TOOL_RESULT_METADATA_FIELDS, "toolResultMetadata");
    return new ToolResultMetadata(
        HistoryValueCodecs.nullablePositiveId(node, "invocationId", "toolResultMetadata"),
        HistoryValueCodecs.requiredPositiveId(node, "assistantEntryId", "toolResultMetadata"),
        JsonCodecSupport.requiredNonNegativeInt(node, "callIndex", "toolResultMetadata"),
        readEnum(
            ToolResultStatus.class,
            JsonCodecSupport.text(node, "status"),
            "toolResultMetadata.status"),
        HistoryValueCodecs.nullableEnum(
            ToolResultReason.class, node, "reason", "toolResultMetadata.reason"),
        node.get("inputReceipt") == null || node.get("inputReceipt").isNull()
            ? null
            : InvocationValuesJson.JSON.read(
                node.get("inputReceipt"), ToolInputReceipt.class, "inputReceipt"));
  }

  // ---------- 通用工具方法 ----------

}
