package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProjector;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker.Decision;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Pending native approvals of one run, keyed by the bridge's approval ID.
 *
 * <p>An entry lives until the native program reports the request closed. Its {@code decision} is
 * the single recorded choice; {@code delivered} stops it from being sent again, and {@code error}
 * keeps the reason when the native program refused it and the user has to choose again.
 */
final class LocalApprovalJournal {
  static final String APPROVALS = "approvals";
  private static final String DECISION = "decision";
  private static final String ERROR = "error";
  private final ObjectNode journal;

  LocalApprovalJournal(ObjectNode journal) {
    this.journal = journal;
  }

  /** With YOLO the request is allowed on arrival; one already shown keeps waiting for the user. */
  void open(LocalStepFrame.Approval frame, Long interactionId, Instant now, boolean yolo) {
    var entry = journal.withObjectProperty(APPROVALS).putObject(frame.requestId());
    entry.put("interactionId", interactionId.toString());
    entry.put("createdAt", now.toEpochMilli());
    entry.put("callId", frame.callId());
    entry.put("tool", frame.tool());
    entry.set("action", HarnessJson.STRICT_DECIMAL.valueToTree(frame.action()));
    entry.put("argumentsJson", LocalStepProjector.arguments(frame.input()));
    entry.put("truncated", Boolean.TRUE.equals(frame.inputTruncated()));
    entry.put("reason", frame.reason());
    entry.put("subagent", frame.subagent());
    if (yolo) {
      decide(entry, null, true, null);
    }
  }

  void close(String approvalId) {
    if (journal.get(APPROVALS) instanceof ObjectNode approvals) {
      approvals.remove(approvalId);
    }
  }

  void clear() {
    journal.remove(APPROVALS);
  }

  /** Null when the native program no longer waits for this approval. */
  @Nullable ObjectNode find(String approvalId) {
    return journal.path(APPROVALS).get(approvalId) instanceof ObjectNode entry ? entry : null;
  }

  @Nullable ObjectNode findInteraction(Long interactionId) {
    String expected = interactionId.toString();
    for (JsonNode entry : journal.path(APPROVALS)) {
      if (entry instanceof ObjectNode object
          && expected.equals(entry.path("interactionId").asString(null))) {
        return object;
      }
    }
    return null;
  }

  static @Nullable JsonNode decision(ObjectNode entry) {
    return entry.get(DECISION);
  }

  static void decide(
      ObjectNode entry, @Nullable UUID decisionId, boolean allow, @Nullable String reason) {
    var decision = entry.putObject(DECISION);
    decision.put("id", decisionId == null ? null : decisionId.toString());
    decision.put("allow", allow);
    decision.put("reason", reason);
    entry.remove(ERROR);
  }

  /** The next decision to deliver. */
  @Nullable Decision next() {
    for (var item : journal.path(APPROVALS).properties()) {
      var entry = (ObjectNode) item.getValue();
      var decision = entry.path(DECISION);
      if (decision.isObject() && !decision.path("delivered").asBoolean()) {
        return new Decision(
            item.getKey(),
            decision.required("allow").asBoolean(),
            decision.path("reason").asString(""));
      }
    }
    return null;
  }

  /** An unknown outcome keeps the decision for another delivery. */
  boolean record(Decision sent, Snapshot reply) {
    var entry = find(sent.approvalId());
    if (entry == null || !(entry.get(DECISION) instanceof ObjectNode decision)) {
      return true;
    }
    if (!reply.error().isEmpty()) {
      if (!Set.of("UNSUPPORTED_CAPABILITY", "INVALID_INPUT").contains(reply.error())) {
        return false;
      }
      refuse(entry, reply.error());
      return true;
    }
    JsonNode receipt;
    try {
      receipt = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, reply.receipt());
    } catch (JacksonException malformed) {
      return false;
    }
    String code = receipt.path("code").asString("");
    if ("accepted".equals(receipt.path("kind").asString()) || "not_pending".equals(code)) {
      // The closing event of the stream removes the entry.
      decision.put("delivered", true);
      return true;
    }
    if (!"rejected".equals(receipt.path("kind").asString())) {
      return false;
    }
    refuse(entry, code.isEmpty() ? "NATIVE_REJECTED" : code);
    return true;
  }

  private static void refuse(ObjectNode entry, String code) {
    entry.remove(DECISION);
    entry.put(ERROR, code);
  }

  /** What the pending list shows; a change invalidates it. */
  static Set<String> projection(JsonNode journal) {
    var visible = new TreeSet<String>();
    for (var item : journal.path(APPROVALS).properties()) {
      if (!item.getValue().has(DECISION)) {
        visible.add(
            item.getValue().required("interactionId").asString()
                + item.getValue().path(ERROR).asString(""));
      }
    }
    return visible;
  }
}
