package fun.fengwk.kkstudio.harness.codec;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** durable Tool approval 状态的严格、确定性 JSON codec。 */
public final class ToolApprovalJsonCodec {

  private static final String CONTEXT = "toolApproval";
  private static final ToolEditReviewJsonCodec EDIT_REVIEW_JSON = new ToolEditReviewJsonCodec();

  public String encode(ToolApproval approval) {
    return InvocationJsonSupport.write(encodeNode(approval), CONTEXT);
  }

  public ObjectNode encodeNode(ToolApproval approval) {
    Objects.requireNonNull(approval, "approval");
    ObjectNode node = InvocationJsonSupport.NODES.objectNode();
    node.put("required", approval.required());
    node.put("decision", approval.decision() == null ? null : approval.decision().name());
    node.put("decisionId", approval.decisionId() == null ? null : approval.decisionId().toString());
    node.put("actorId", approval.actorId() == null ? null : approval.actorId().toString());
    node.put("reason", approval.reason());
    node.put(
        "requestedAt", approval.requestedAt() == null ? null : approval.requestedAt().toString());
    node.put("decidedAt", approval.decidedAt() == null ? null : approval.decidedAt().toString());
    if (approval.editReview() != null) {
      node.set("editReview", EDIT_REVIEW_JSON.encodeNode(approval.editReview()));
    }
    return node;
  }

  public ToolApproval decode(String json) {
    return decodeNode(InvocationJsonSupport.parse(json, CONTEXT));
  }

  public ToolApproval decodeNode(JsonNode value) {
    ObjectNode node = InvocationJsonSupport.object(value, CONTEXT);
    ToolEditReview editReview = null;
    if (node.has("editReview")) {
      editReview = EDIT_REVIEW_JSON.decodeNode(node.get("editReview"));
    }
    ObjectNode facts = node.deepCopy();
    facts.remove("editReview");
    InvocationJsonSupport.requireFields(
        facts,
        CONTEXT,
        "required",
        "decision",
        "decisionId",
        "actorId",
        "reason",
        "requestedAt",
        "decidedAt");
    boolean required = JsonCodecSupport.requiredBoolean(node, "required", CONTEXT);
    ToolApprovalDecision decision =
        InvocationJsonSupport.nullableEnum(node, "decision", ToolApprovalDecision.class, CONTEXT);
    UUID decisionId = InvocationJsonSupport.nullableUuid(node, "decisionId", CONTEXT);
    Long actorId = HistoryValueCodecs.nullablePositiveId(node, "actorId", CONTEXT);
    String reason = InvocationJsonSupport.nullableText(node, "reason", CONTEXT);
    Instant requestedAt = InvocationJsonSupport.nullableInstant(node, "requestedAt", CONTEXT);
    Instant decidedAt = InvocationJsonSupport.nullableInstant(node, "decidedAt", CONTEXT);
    return new ToolApproval(
        required, decision, decisionId, actorId, reason, requestedAt, decidedAt, editReview);
  }
}
