package fun.fengwk.kkstudio.harness.local;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Bridge envelope validation and deterministic tool invocation identity. */
public final class LocalStepProtocol {
  private LocalStepProtocol() {}

  /** Stable identity scoped to an execution, independent of clocks and random ID generators. */
  public static UUID invocationId(UUID executionId, String callId) {
    if (executionId == null
        || callId == null
        || callId.isBlank()
        || callId.getBytes(StandardCharsets.UTF_8).length > 256) {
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
      frame = HarnessJson.STRICT_DECIMAL.readTree(json);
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
    JsonNode frame = parseEnvelope(json);
    rejectIdentifiers(frame);
    replaceNul(frame);
    String type = frame.path("type").asString();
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
          case "ended" -> LocalStepFrame.Ended.class;
          default -> throw new ProtocolException("Unknown frame type");
        };
    ObjectNode payload = ((ObjectNode) frame).deepCopy();
    payload.remove("type");
    if (target == LocalStepFrame.Question.class) {
      if (payload.has("questionJson")) {
        throw new ProtocolException("Unknown field: questionJson");
      }
      validateQuestion(payload.get("question"));
      payload.put("questionJson", payload.remove("question").toString());
    }
    validateRecord(payload, target);
    if (target == LocalStepFrame.Session.class && frame.path("seq").asLong() != 1) {
      throw new ProtocolException("session requires seq 1");
    }
    return HarnessJson.STRICT_DECIMAL.treeToValue(payload, target);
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
          "questionJson");

  private static void validateRecord(JsonNode node, Class<?> type) {
    if (node == null || !node.isObject()) {
      throw new ProtocolException("Expected object: " + type.getSimpleName());
    }
    Set<String> allowed = new HashSet<>();
    for (RecordComponent field : type.getRecordComponents()) {
      String key = field.getName();
      allowed.add(key);
      JsonNode value = node.get(key);
      // callId is optional on a job snapshot, required on a tool frame.
      boolean required = field.getType().isPrimitive() || REQUIRED.contains(key);
      if (type == LocalStepFrame.JobData.class && key.equals("callId")) {
        required = false;
      }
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
          case "callId", "jobId" -> 256;
          default -> Integer.MAX_VALUE;
        };
    if (text.getBytes(StandardCharsets.UTF_8).length > limit
        || (Set.of("title", "activity").contains(key)
            && text.codePointCount(0, text.length()) > 200)
        || (Set.of(
                    "callId",
                    "jobId",
                    "title",
                    "tool",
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
    if (key.equals("kind")) {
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
    if (values != null && !values.contains(text)) {
      throw new ProtocolException("Invalid enum: " + key);
    }
    if (key.equals("amount") && !text.matches("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")) {
      throw new ProtocolException("Invalid amount");
    }
    if (key.equals("startedAt") || key.equals("endedAt")) {
      try {
        Instant.parse(text);
      } catch (DateTimeParseException e) {
        throw new ProtocolException("Invalid timestamp: " + key);
      }
    }
  }

  private static void rejectIdentifiers(JsonNode frame) {
    rejectIdentifier(frame, "streamEpoch");
    String type = frame.path("type").asString();
    switch (type) {
      case "session" -> rejectIdentifier(frame, "nativeSessionId");
      case "tool" -> rejectIdentifier(frame, "callId");
      case "input", "question" -> rejectIdentifier(frame, "requestId");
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

  private static void replaceNul(JsonNode node) {
    if (node.isObject()) {
      ObjectNode object = (ObjectNode) node;
      List<String> names = new ArrayList<>();
      object.propertyNames().forEach(names::add);
      for (String name : names) {
        String replacedName = name.replace('\0', '\uFFFD');
        JsonNode child = object.remove(name);
        if (child.isString()) {
          object.put(replacedName, child.asString().replace('\0', '\uFFFD'));
        } else {
          replaceNul(child);
          object.set(replacedName, child);
        }
      }
    } else if (node.isArray()) {
      ArrayNode array = (ArrayNode) node;
      for (int i = 0; i < array.size(); i++) {
        JsonNode child = array.get(i);
        if (child.isString()) {
          String text = child.asString();
          if (text.indexOf('\0') >= 0) {
            array.set(i, text.replace('\0', '\uFFFD'));
          }
        } else {
          replaceNul(child);
        }
      }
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
