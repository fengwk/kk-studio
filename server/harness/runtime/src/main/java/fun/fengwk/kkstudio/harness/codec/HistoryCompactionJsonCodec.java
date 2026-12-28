package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.object;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.orderedSet;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.readEnum;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;

import java.util.Set;

/** COMPACTION_START 内嵌压缩元数据的值形态。 */
final class HistoryCompactionJsonCodec {

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private static final Set<String> COMPACTION_METADATA_FIELDS =
      orderedSet("mode", "trigger", "cutEntryId", "childThreadId", "joinInvocationId");
  private static final String LABEL = "COMPACTION_START.compaction";

  private HistoryCompactionJsonCodec() {}

  static ObjectNode encodeCompaction(CompactionStart start) {
    ObjectNode node = NODES.objectNode();
    node.put("mode", start.mode().name());
    node.put("trigger", start.trigger().name());
    if (start.cutEntryId() == null) {
      node.putNull("cutEntryId");
    } else {
      node.put("cutEntryId", start.cutEntryId().toString());
    }
    if (start.childThreadId() == null) {
      node.putNull("childThreadId");
    } else {
      node.put("childThreadId", start.childThreadId().toString());
    }
    if (start.joinInvocationId() == null) {
      node.putNull("joinInvocationId");
    } else {
      node.put("joinInvocationId", start.joinInvocationId().toString());
    }
    return node;
  }

  static CompactionStart decodeCompaction(JsonNode value) {
    ObjectNode node = object(value, LABEL);
    JsonCodecSupport.requireFields(node, COMPACTION_METADATA_FIELDS, LABEL);
    return new CompactionStart(
        readEnum(
            CompactionMode.class,
            JsonCodecSupport.text(node, "mode"),
            LABEL + ".mode"),
        readEnum(
            CompactionTrigger.class,
            JsonCodecSupport.text(node, "trigger"),
            LABEL + ".trigger"),
        HistoryValueCodecs.nullablePositiveId(node, "cutEntryId", LABEL),
        HistoryValueCodecs.nullablePositiveId(node, "childThreadId", LABEL),
        HistoryValueCodecs.nullablePositiveId(node, "joinInvocationId", LABEL));
  }
}
