package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.object;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.orderedSet;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.requireFields;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.write;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.JsonObjects;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Typed Thread command payload 的严格、确定性 JSON codec。
 *
 * <p>command type 本身不编码：durable {@code kind} 单列与 HTTP DTO 外层 discriminator 负责类型。 USER/CUSTOM 的
 * {@code message} 子树委派 {@link AgentMessageJsonCodec}。
 *
 * <p>codec 边界拒绝：未知 / 缺失 / 错误类型 / 显式 JSON null（除规定 optional 字段）；trailing token（共享 {@link
 * ObjectMapper} 启用 {@link DeserializationFeature#FAIL_ON_TRAILING_TOKENS}）；duplicate field（启用
 * {@link StreamReadFeature#STRICT_DUPLICATE_DETECTION}）。字段顺序固定；list 顺序保留。
 */
public final class ThreadCommandPayloadJsonCodec {

  private static final ObjectMapper MAPPER = HarnessJson.STRICT_DECIMAL;

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private static final Set<String> USER_MESSAGE_FIELDS = orderedSet("message");

  private static final AgentMessageJsonCodec MESSAGE_CODEC = new AgentMessageJsonCodec();

  public ThreadCommandPayloadJsonCodec() {}

  /** 把 {@link ThreadCommandPayload} 编码为 canonical JSON 文本；不包含 command type discriminator。 */
  public String encode(ThreadCommandPayload payload) {
    Objects.requireNonNull(payload, "payload");
    return write(MAPPER, encodeNode(payload), "cannot encode thread command payload JSON");
  }

  /**
   * 计算 client command 的 canonical request hash：SHA-256（小写 hex，64 字符）作用于显式 canonical 信封 {@code
   * {"type":<ThreadCommandType>,"payload":<request payload>}}。
   *
   * <p>信封同时包含 command type 与 raw 请求 payload（含 ordered contents 与 uploadId），因此不同 type 的 payload 即使
   * JSON 形状相同也不会碰撞；同一 raw 请求永远得到同一 hash；durable 表示（如附件已物化为 RESOURCE）不影响 hash。
   */
  public static String requestHash(ThreadCommandPayload payload) {
    Objects.requireNonNull(payload, "payload");
    byte[] canonical =
        write(
                MAPPER,
                encodeRequestEnvelopeNode(payload),
                "cannot encode thread command payload JSON")
            .getBytes(StandardCharsets.UTF_8);
    return Sha256.hex(canonical);
  }

  /** 编码 request hash 的 canonical 信封节点：{@code type}（command discriminator）+ {@code payload}。 */
  private static ObjectNode encodeRequestEnvelopeNode(ThreadCommandPayload payload) {
    Objects.requireNonNull(payload, "payload");
    ObjectNode envelope = NODES.objectNode();
    envelope.put("type", payload.type().name());
    envelope.set("payload", encodeRequestNode(payload));
    return envelope;
  }

  /**
   * 把 canonical JSON 文本按指定 {@link ThreadCommandType} 解码为对应 payload；任何非法结构抛 {@link
   * IllegalArgumentException}。
   */
  public ThreadCommandPayload decode(ThreadCommandType type, String json) {
    return decode(type, json, UNRESOLVED_IDENTITY);
  }

  /** 按 {@code identity} 引用 UUID 通过平台快照解析器恢复内存 {@link TurnIdentity}；缺失快照直接拒绝。 */
  public ThreadCommandPayload decode(
      ThreadCommandType type, String json, Function<UUID, TurnIdentity> identityResolver) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(json, "json");
    Objects.requireNonNull(identityResolver, "identityResolver");
    JsonNode root;
    try {
      root = JsonCodecSupport.readTree(MAPPER, json);
    } catch (JacksonException error) {
      throw new IllegalArgumentException(
          "malformed " + type.name() + " command payload JSON", error);
    }
    // Jackson 3 空白输入返回 MissingNode（Jackson 2 返回 null），两者都必须判为 malformed。
    if (root == null || root.isMissingNode()) {
      throw new IllegalArgumentException("malformed " + type.name() + " command payload JSON");
    }
    return decodeNode(type, root, identityResolver);
  }

  /** 从已解析的 {@link JsonNode} 解码并用给定解析器按引用恢复 {@code identity}，供适配器单次解析后复用语法树。 */
  public ThreadCommandPayload decodeNode(
      ThreadCommandType type, JsonNode value, Function<UUID, TurnIdentity> identityResolver) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(identityResolver, "identityResolver");
    return switch (type) {
      case USER_MESSAGE -> decodeUserMessage(value, identityResolver);
      case CUSTOM_MESSAGE -> decodeCustomMessage(value, identityResolver);
      case NOTIFICATION -> new NotificationCommandPayload(
          HistoryEntryPayloadJsonCodec.decodeNotification(value));
    };
  }

  // ---------- 编码器 ----------

  /**
   * 把 {@link ThreadCommandPayload} 编码为 deterministic canonical {@link ObjectNode}；String API 委派此方法。
   */
  public ObjectNode encodeNode(ThreadCommandPayload payload) {
    Objects.requireNonNull(payload, "payload");
    return encodeNode(payload, false);
  }

  /** 请求形态编码：USER/CUSTOM message 内容使用支持瞬时 ATTACHMENT 的请求 codec。 */
  private static ObjectNode encodeRequestNode(ThreadCommandPayload payload) {
    return encodeNode(payload, true);
  }

  private static ObjectNode encodeNode(ThreadCommandPayload payload, boolean requestForm) {
    return switch (payload) {
      case UserMessageCommandPayload value -> {
        ObjectNode node = NODES.objectNode();
        node.set(
            "message",
            requestForm
                ? MESSAGE_CODEC.encodeRequestNode(value.message())
                : MESSAGE_CODEC.encodeNode(value.message()));
        if (!requestForm && value.identity() != null) {
          node.put("identity", value.identity().turnId().toString());
        }
        if (!requestForm && value.appendToTurnId() != null) {
          node.put("appendToTurnId", value.appendToTurnId().toString());
        }
        if (!requestForm && value.settings() != null) {
          node.set("settings", HistoryValueCodecs.encodeBranchSettings(value.settings()));
        }
        if (!requestForm && value.preparationJson() != null) {
          node.set("preparation", JsonObjects.parseObject(value.preparationJson(), "preparation"));
        }
        yield node;
      }
        // CUSTOM_MESSAGE 永远使用 durable message 形态：request hash 同样基于 durable 形态，
        // attachment / media 内容在 durable codec 中确定性拒绝。
      case CustomMessageCommandPayload value -> {
        ObjectNode node = NODES.objectNode();
        node.set("message", MESSAGE_CODEC.encodeNode(value.message()));
        if (value.identity() != null) {
          node.put("identity", value.identity().turnId().toString());
        }
        yield node;
      }
      case NotificationCommandPayload value -> HistoryEntryPayloadJsonCodec.encodeNotification(
          value.notification());
    };
  }

  // ---------- 解码器 ----------

  private static final Function<UUID, TurnIdentity> UNRESOLVED_IDENTITY =
      id -> {
        throw new IllegalArgumentException(
            "turn identity reference " + id + " requires platform snapshot resolution");
      };

  private static UserMessageCommandPayload decodeUserMessage(
      JsonNode value, Function<UUID, TurnIdentity> identityResolver) {
    ObjectNode node = object(value, "USER_MESSAGE");
    requireFields(
        node,
        USER_MESSAGE_FIELDS,
        Set.of("identity", "appendToTurnId", "settings", "preparation"),
        "USER_MESSAGE");
    BranchSettings settings =
        node.has("settings")
            ? HistoryValueCodecs.decodeBranchSettings(node.get("settings"), "USER_MESSAGE.settings")
            : null;
    String preparationJson =
        node.has("preparation")
            ? JsonObjects.write(object(node.get("preparation"), "USER_MESSAGE.preparation"))
            : null;
    return new UserMessageCommandPayload(
        MESSAGE_CODEC.decodeNode(node.get("message")),
        decodeIdentity(node, "USER_MESSAGE", identityResolver),
        node.has("appendToTurnId") ? requiredUuid(node, "appendToTurnId", "USER_MESSAGE") : null,
        settings,
        preparationJson);
  }

  private static CustomMessageCommandPayload decodeCustomMessage(
      JsonNode value, Function<UUID, TurnIdentity> identityResolver) {
    ObjectNode node = object(value, "CUSTOM_MESSAGE");
    requireFields(node, orderedSet("message"), Set.of("identity"), "CUSTOM_MESSAGE");
    return new CustomMessageCommandPayload(
        MESSAGE_CODEC.decodeNode(node.get("message")),
        decodeIdentity(node, "CUSTOM_MESSAGE", identityResolver));
  }

  private static TurnIdentity decodeIdentity(
      ObjectNode node, String context, Function<UUID, TurnIdentity> identityResolver) {
    return node.has("identity")
        ? HistoryEntryPayloadJsonCodec.resolveIdentity(
            node.get("identity"), context + ".identity", identityResolver)
        : null;
  }

  private static UUID requiredUuid(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString()) {
      throw new IllegalArgumentException(context + "." + field + " must be a UUID string");
    }
    try {
      return Uuids.parseCanonical(value.stringValue(), context + "." + field);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(context + "." + field + " must be a UUID string", error);
    }
  }
}
