package fun.fengwk.kkstudio.harness.local;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Bridge envelope validation and deterministic tool invocation identity. */
public final class LocalStepProtocol {
  private static final int MAX_CALL_ID_BYTES = 256;

  private LocalStepProtocol() {}

  /** Stable identity scoped to an execution, independent of clocks and random ID generators. */
  public static UUID invocationId(UUID executionId, String callId) {
    if (executionId == null
        || callId == null
        || callId.isBlank()
        || callId.getBytes(StandardCharsets.UTF_8).length > MAX_CALL_ID_BYTES) {
      throw new ProtocolException("Invalid invocation identity");
    }
    return UUID.nameUUIDFromBytes(
        ("local-step-tool:" + executionId + ":" + callId).getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Parses only the common envelope, not a type-specific frame payload. Payload validation must
   * precede any projection state change. Error messages deliberately omit untrusted payload values.
   */
  private static JsonNode parseEnvelope(String json) {
    final JsonNode frame;
    try {
      frame = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, json);
    } catch (JacksonException e) {
      throw new ProtocolException("Invalid frame JSON");
    }
    if (frame == null || !frame.isObject()) {
      throw new ProtocolException("Expected frame object");
    }
    requiredString(frame, "streamEpoch");
    requiredString(frame, "type");
    JsonNode seq = frame.get("seq");
    if (seq == null || !seq.isIntegralNumber() || !seq.canConvertToLong() || seq.asLong() < 1) {
      throw new ProtocolException("Expected positive integral seq");
    }
    return frame;
  }

  /** Decodes a complete strictly typed fact, rejecting unknown fields recursively. */
  public static LocalStepFrame decode(String json) {
    JsonNode envelope = parseEnvelope(json);
    rejectIdentifiers(envelope);
    String type = envelope.path("type").asString();
    Class<? extends LocalStepFrame> target =
        switch (type) {
          case "session" -> LocalStepFrame.Session.class;
          case "text" -> LocalStepFrame.Text.class;
          case "thinking" -> LocalStepFrame.Thinking.class;
          case "tool" -> LocalStepFrame.Tool.class;
          case "step" -> LocalStepFrame.Step.class;
          case "job" -> LocalStepFrame.Job.class;
          case "input" -> LocalStepFrame.Input.class;
          case "waiting" -> LocalStepFrame.Waiting.class;
          case "resumed" -> LocalStepFrame.Resumed.class;
          case "compaction" -> LocalStepFrame.Compaction.class;
          case "question" -> LocalStepFrame.Question.class;
          case "approval" -> LocalStepFrame.Approval.class;
          case "approval_closed" -> LocalStepFrame.ApprovalClosed.class;
          case "subagent" -> LocalStepFrame.Subagent.class;
          case "subagent_item" -> LocalStepFrame.SubagentItem.class;
          case "subagent_dropped" -> LocalStepFrame.SubagentDropped.class;
          case "ended" -> LocalStepFrame.Ended.class;
          default -> throw new ProtocolException("Unknown frame type");
        };
    ObjectNode payload = ((ObjectNode) envelope).deepCopy();
    payload.remove("type");
    JsonNode question = null;
    if (target == LocalStepFrame.Question.class) {
      if (payload.has("questionJson")) {
        throw new ProtocolException("Unknown field: questionJson");
      }
      question = payload.remove("question");
      validateQuestion(question);
      payload.put("questionJson", question.toString());
    }
    validateRecord(payload, target);
    if (target == LocalStepFrame.Session.class && envelope.path("seq").asLong() != 1) {
      throw new ProtocolException("session requires seq 1");
    }
    if (question != null) {
      payload.put("questionJson", NullCharacters.replace(question).toString());
    }
    return HarnessJson.STRICT_DECIMAL.treeToValue(NullCharacters.replace(payload), target);
  }

  private static final Set<String> REQUIRED =
      Set.of(
          "streamEpoch",
          "type",
          "nativeSessionId",
          "capabilities",
          "text",
          "callId",
          "state",
          "tool",
          "action",
          "job",
          "jobId",
          "kind",
          "status",
          "title",
          "startedAt",
          "requestId",
          "trigger",
          "outcome",
          "amount",
          "currency",
          "path",
          "questionJson",
          "subagentId");

  /** Fields that other frames require. */
  private static final Map<Class<?>, Set<String>> OPTIONAL =
      Map.of(
          LocalStepFrame.JobData.class, Set.of("callId"),
          LocalStepFrame.Approval.class, Set.of("callId"),
          LocalStepFrame.Subagent.class, Set.of("callId", "title"),
          LocalStepFrame.SubagentItem.class, Set.of("text", "tool"));

  /** Every finite JavaScript number fits; larger exponents would expand into huge decimal text. */
  private static final Pattern AMOUNT =
      Pattern.compile("[0-9]{1,32}(?:\\.[0-9]{1,32})?(?:[eE][+-]?[0-9]{1,3})?");

  private static void validateRecord(JsonNode node, Class<?> type) {
    if (node == null || !node.isObject()) {
      throw new ProtocolException("Expected object: " + type.getSimpleName());
    }
    Set<String> allowed = new HashSet<>();
    for (RecordComponent field : type.getRecordComponents()) {
      String key = field.getName();
      allowed.add(key);
      JsonNode value = node.get(key);
      boolean required =
          field.getType().isPrimitive()
              || (REQUIRED.contains(key) && !OPTIONAL.getOrDefault(type, Set.of()).contains(key));
      if (value == null) {
        if (required) {
          throw new ProtocolException("Missing field: " + key);
        }
        continue;
      }
      validateValue(value, field.getGenericType(), key, type);
    }
    for (String key : node.propertyNames()) {
      if (!allowed.contains(key)) {
        throw new ProtocolException("Unknown field: " + key);
      }
    }
    if (type == LocalStepFrame.SubagentItem.class
        && (node.has("tool") == node.has("text")
            || node.has("tool") != node.path("kind").asString().equals("tool"))) {
      throw new ProtocolException("Subagent item content does not match its kind");
    }
    if (type == LocalStepFrame.Usage.class
        && node.path("reasoning").asLong(0) > node.get("output").asLong()) {
      throw new ProtocolException("Reasoning tokens exceed output tokens");
    }
  }

  private static void validateValue(JsonNode value, Type declared, String key, Class<?> owner) {
    if (declared instanceof ParameterizedType parameterized) {
      if (!value.isArray() || (key.equals("fileChanges") && value.size() > 32)) {
        throw new ProtocolException("Invalid array: " + key);
      }
      for (JsonNode item : value) {
        validateValue(item, parameterized.getActualTypeArguments()[0], key, owner);
      }
      return;
    }
    Class<?> type = (Class<?>) declared;
    if (type.isRecord()) {
      validateRecord(value, type);
      return;
    }
    if (type == boolean.class || type == Boolean.class) {
      if (!value.isBoolean()) {
        throw new ProtocolException("Invalid boolean: " + key);
      }
      return;
    }
    if (type == long.class || type == Long.class || type == int.class || type == Integer.class) {
      if (!value.isIntegralNumber()
          || !value.canConvertToLong()
          || ((type == int.class || type == Integer.class) && !value.canConvertToInt())
          || (!key.equals("exitCode")
              && value.asLong() < (Set.of("seq", "step").contains(key) ? 1 : 0))) {
        throw new ProtocolException("Invalid integer: " + key);
      }
      return;
    }
    if (!value.isString()) {
      throw new ProtocolException("Invalid string: " + key);
    }
    String text = value.asString();
    int limit =
        switch (key) {
          case "text", "report", "error" -> 16 << 10;
          case "input" -> 32 << 10;
          case "callId" -> MAX_CALL_ID_BYTES;
          case "jobId", "subagentId", "parentId" -> 256;
          case "reason" -> 4 << 10;
          default -> Integer.MAX_VALUE;
        };
    if (text.getBytes(StandardCharsets.UTF_8).length > limit
        || (Set.of("title", "activity").contains(key) && !JobTitles.withinLimit(text))
        || (key.equals("tool") && !canonicalName(text, 256))
        || (key.equals("trigger")
            && !canonicalName(text, NativeCompactionPayload.TRIGGER_MAX_LENGTH))
        || (Set.of(
                    "callId",
                    "jobId",
                    "subagentId",
                    "parentId",
                    "title",
                    "nativeSessionId",
                    "requestId",
                    "currency",
                    "streamEpoch")
                .contains(key)
            && text.isBlank())) {
      throw new ProtocolException("Invalid string length: " + key);
    }
    Set<String> values = null;
    if (key.equals("state")) {
      values = Set.of("started", "ended");
    }
    if (key.equals("result")) {
      values = Set.of("ok", "failed", "cancelled", "unknown");
    }
    if (key.equals("status") && owner == LocalStepFrame.JobData.class) {
      values =
          Set.of("RUNNING", "STOPPING", "COMPLETED", "FAILED", "TIMED_OUT", "CANCELLED", "UNKNOWN");
    }
    if (key.equals("status") && owner == LocalStepFrame.Subagent.class) {
      values = Set.of("RUNNING", "COMPLETED", "FAILED", "CANCELLED", "UNKNOWN");
    }
    if (key.equals("kind")) {
      if (owner == LocalStepFrame.SubagentItem.class) {
        values = Set.of("text", "thinking", "tool");
      }
      if (owner == LocalStepFrame.Action.class) {
        values =
            Set.of(
                "run_command",
                "read_file",
                "edit_file",
                "search",
                "web",
                "fetch",
                "subagent",
                "mcp",
                "wait",
                "other");
      }
      if (owner == LocalStepFrame.JobData.class) {
        values = Set.of("SUBAGENT", "SHELL", "OTHER");
      }
      if (owner == LocalStepFrame.Outcome.class) {
        values = Set.of("completed", "aborted", "failed", "handled");
      }
    }
    if (key.equals("outcome") && owner == LocalStepFrame.ApprovalClosed.class) {
      values = Set.of("allowed", "denied", "withdrawn");
    }
    if (values != null && !values.contains(text)) {
      throw new ProtocolException("Invalid enum: " + key);
    }
    if (key.equals("amount") && !AMOUNT.matcher(text).matches()) {
      throw new ProtocolException("Invalid amount");
    }
    if (key.equals("startedAt")) {
      try {
        Instant.parse(text);
      } catch (DateTimeParseException e) {
        throw new ProtocolException("Invalid timestamp: " + key);
      }
    }
  }

  private static boolean canonicalName(String text, int limit) {
    return !text.isBlank() && text.equals(text.strip()) && text.length() <= limit;
  }

  private static void rejectIdentifiers(JsonNode frame) {
    rejectIdentifier(frame, "streamEpoch");
    String type = frame.path("type").asString();
    switch (type) {
      case "session" -> rejectIdentifier(frame, "nativeSessionId");
      case "tool" -> rejectIdentifier(frame, "callId");
      case "input", "question", "approval_closed" -> rejectIdentifier(frame, "requestId");
      case "subagent", "subagent_dropped" -> {
        rejectIdentifier(frame, "subagentId");
        rejectIdentifier(frame, "parentId");
        rejectIdentifier(frame, "callId");
      }
      case "subagent_item" -> {
        rejectIdentifier(frame, "subagentId");
        if (frame.path("tool").isObject()) {
          rejectIdentifier(frame.path("tool"), "callId");
        }
      }
      case "approval" -> {
        rejectIdentifier(frame, "requestId");
        rejectIdentifier(frame, "callId");
      }
      case "job" -> {
        JsonNode job = frame.get("job");
        if (job != null && job.isObject()) {
          rejectIdentifier(job, "jobId");
          rejectIdentifier(job, "callId");
        }
      }
      default -> {}
    }
  }

  private static void rejectIdentifier(JsonNode scope, String field) {
    JsonNode value = scope.get(field);
    if (value != null && value.isString() && value.asString().indexOf('\0') >= 0) {
      throw new ProtocolException("Invalid identifier: " + field);
    }
  }

  private static void validateQuestion(JsonNode node) {
    if (node == null || !node.isObject() || node.size() != 1 || !node.path("questions").isArray()) {
      throw new ProtocolException("Invalid question prompt");
    }
    for (JsonNode item : node.path("questions")) {
      if (!item.isObject()) {
        throw new ProtocolException("Invalid question item");
      }
      for (String key : item.propertyNames()) {
        if (!Set.of("id", "question", "header", "options", "multiSelect", "allowOther", "secret")
            .contains(key)) {
          throw new ProtocolException("Unknown question field");
        }
      }
      for (String key : Set.of("id", "question")) {
        requiredString(item, key);
      }
      if (item.has("header") && !item.get("header").isString()) {
        throw new ProtocolException("Invalid header");
      }
      for (String key : Set.of("multiSelect", "allowOther", "secret")) {
        if (!item.path(key).isBoolean()) {
          throw new ProtocolException("Missing question flag");
        }
      }
      if (item.has("options")) {
        if (!item.get("options").isArray()) {
          throw new ProtocolException("Invalid options");
        }
        for (JsonNode option : item.get("options")) {
          requiredString(option, "label");
          for (String key : option.propertyNames()) {
            if (!Set.of("label", "description").contains(key) || !option.get(key).isString()) {
              throw new ProtocolException("Invalid option field");
            }
          }
        }
      }
    }
  }

  private static void requiredString(JsonNode frame, String key) {
    JsonNode value = frame.get(key);
    if (value == null || !value.isString() || value.asString().isBlank()) {
      throw new ProtocolException("Expected nonblank string: " + key);
    }
  }

  /** A malformed bridge frame; payload values are deliberately omitted. */
  public static final class ProtocolException extends IllegalArgumentException {
    public ProtocolException(String message) {
      super(message);
    }
  }
}
