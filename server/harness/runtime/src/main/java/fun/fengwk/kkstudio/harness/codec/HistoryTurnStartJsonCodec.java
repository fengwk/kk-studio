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

/** TURN_START 的嵌套值形态：compaction start。 */
final class HistoryTurnStartJsonCodec {

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private static final Set<String> COMPACTION_START_FIELDS =
      orderedSet(
          "mode", "trigger", "outputBudget", "cutEntryId", "childThreadId", "joinInvocationId");

  private HistoryTurnStartJsonCodec() {}

  static ObjectNode encodeCompactionStart(CompactionStart start) {
    ObjectNode node = NODES.objectNode();
    node.put("mode", start.mode().name());
    node.put("trigger", start.trigger().name());
    if (start.outputBudget() == null) {
      node.putNull("outputBudget");
    } else {
      node.put("outputBudget", start.outputBudget());
    }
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

  static CompactionStart decodeNullableCompactionStart(JsonNode value) {
    if (value.isNull()) {
      return null;
    }
    ObjectNode node = object(value, "TURN_START.compaction");
    JsonCodecSupport.requireFields(node, COMPACTION_START_FIELDS, "TURN_START.compaction");
    return new CompactionStart(
        readEnum(
            CompactionMode.class,
            HistoryValueCodecs.text(node, "mode"),
            "TURN_START.compaction.mode"),
        readEnum(
            CompactionTrigger.class,
            HistoryValueCodecs.text(node, "trigger"),
            "TURN_START.compaction.trigger"),
        HistoryValueCodecs.nullablePositiveLong(node, "outputBudget", "TURN_START.compaction"),
        HistoryValueCodecs.nullablePositiveId(node, "cutEntryId", "TURN_START.compaction"),
        HistoryValueCodecs.nullablePositiveId(node, "childThreadId", "TURN_START.compaction"),
        HistoryValueCodecs.nullablePositiveId(node, "joinInvocationId", "TURN_START.compaction"));
  }
}
