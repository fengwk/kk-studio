package fun.fengwk.kkstudio.harness.model.provider.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.bool;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.decodeNullableText;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.object;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.orderedSet;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.requireFields;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.text;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.util.Set;

/**
 * {@link ProviderBlockData} 的严格、确定性 JSON 编解码。
 *
 * <p>字段与顺序对所有宿主一致；{@code context} 是调用方节点中该数据的字段路径，用于错误消息回显。
 */
public final class ProviderBlockDataJsonCodec {

  private static final Set<String> FIELDS =
      orderedSet(
          "protocol",
          "affinity",
          "signature",
          "encryptedContent",
          "itemId",
          "itemType",
          "contentType",
          "refusal",
          "thought",
          "itemStart",
          "nativeFields");

  private static final Set<String> AFFINITY_FIELDS =
      orderedSet("providerType", "providerName", "modelId");

  private ProviderBlockDataJsonCodec() {}

  /** 若数据非 null，在 {@code node} 写入 {@code providerBlockData} 对象；字段顺序固定。 */
  public static void encode(ObjectNode node, ProviderBlockData data) {
    if (data == null) {
      return;
    }
    ObjectNode encoded = node.putObject("providerBlockData");
    encoded.put("protocol", data.protocol().wireValue());
    ObjectNode affinity = encoded.putObject("affinity");
    affinity.put("providerType", data.affinity().providerType().wireValue());
    affinity.put("providerName", data.affinity().providerName());
    affinity.put("modelId", data.affinity().modelId());
    encoded.put("signature", data.signature());
    encoded.put("encryptedContent", data.encryptedContent());
    encoded.put("itemId", data.itemId());
    encoded.put("itemType", data.itemType());
    encoded.put("contentType", data.contentType());
    encoded.put("refusal", data.refusal());
    encoded.put("thought", data.thought());
    encoded.put("itemStart", data.itemStart());
    encoded.set("nativeFields", data.nativeFields());
  }

  /** 读取 {@code node} 中可选的 {@code providerBlockData}；字段缺失返回 null，存在则严格校验。 */
  public static ProviderBlockData decode(ObjectNode node, String context) {
    JsonNode value = node.get("providerBlockData");
    if (value == null) {
      return null;
    }
    ObjectNode data = object(value, context);
    requireFields(data, FIELDS, context);
    ProviderReplayFormat protocol = ProviderReplayFormat.fromWireValue(text(data, "protocol"));
    String affinityContext = context + ".affinity";
    ObjectNode affinity = object(data.get("affinity"), affinityContext);
    requireFields(affinity, AFFINITY_FIELDS, affinityContext);
    ProviderType providerType;
    try {
      providerType = ProviderType.fromWireValue(text(affinity, "providerType"));
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("unsupported provider type", error);
    }
    ProviderReplayAffinity providerAffinity =
        new ProviderReplayAffinity(
            providerType,
            JsonCodecSupport.requiredNonBlankText(affinity, "providerName", affinityContext),
            JsonCodecSupport.requiredNonBlankText(affinity, "modelId", affinityContext));
    return new ProviderBlockData(
        protocol,
        providerAffinity,
        decodeNullableText(data, "signature"),
        decodeNullableText(data, "encryptedContent"),
        decodeNullableText(data, "itemId"),
        decodeNullableText(data, "itemType"),
        decodeNullableText(data, "contentType"),
        bool(data, "refusal"),
        JsonCodecSupport.nullableBoolean(data, "thought", context),
        bool(data, "itemStart"),
        data.get("nativeFields"));
  }
}
