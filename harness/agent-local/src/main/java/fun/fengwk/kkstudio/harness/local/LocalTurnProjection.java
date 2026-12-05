package fun.fengwk.kkstudio.harness.local;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reconstructs the root Local turn's public result from replayable A1/OAR events. */
public final class LocalTurnProjection {
  private static final ObjectMapper MAPPER = HarnessJson.STRICT_DECIMAL;
  private static final ModelUsage UNKNOWN_USAGE = new ModelUsage(0, 0, 0, 0, Map.of(), null, null);
  private static final int MAX_TEXT_CHARS = 256 * 1024;

  private LocalTurnProjection() {}

  /** Returns the updated private projection JSON. Only root text deltas are accumulated. */
  public static String runtimeEvent(String projectionJson, String eventJson) {
    ObjectNode projection = parseProjection(projectionJson);
    JsonNode envelope = parseObject(eventJson, "eventJson");
    if (!"event".equals(text(envelope, "type"))) {
      return write(projection);
    }
    JsonNode event = envelope.get("event");
    if (event == null || !event.isObject() || projection.path("overflow").asBoolean()) {
      return write(projection);
    }
    if (!rootEvent(event)) {
      return write(projection);
    }
    switch (text(event, "kind")) {
      case "text_delta" -> projection.put(
          "text", projection.path("text").asString("") + text(event, "text"));
      case "reasoning" -> {
        var content = event.path("content");
        if ("text".equals(text(content, "kind"))) {
          projection.put(
              "thinking", projection.path("thinking").asString("") + text(content, "text"));
        }
      }
      case "tool_call_started", "tool_call_input", "tool_call_ended" -> toolEvent(
          projection, event);
      case "usage" -> {
        var usage = event.path("usage");
        var tokens = usage.has("total") ? usage.get("total") : usage.get("tokens");
        if (tokens != null && tokens.isObject()) {
          projection.set("tokens", tokens);
        }
      }
      default -> {}
    }
    String encoded = write(projection);
    return encoded.length() <= MAX_TEXT_CHARS ? encoded : "{\"overflow\":true}";
  }

  private static boolean rootEvent(JsonNode event) {
    JsonNode agentPath = event.path("agentPath");
    return agentPath.isArray() && agentPath.isEmpty();
  }

  /** Only root text and reasoning contribute to the live assistant output. */
  public static ProviderStreamEvent delta(JsonNode envelope, String checkpoint) {
    JsonNode event = envelope.path("event");
    if (!rootEvent(event) || parseProjection(checkpoint).path("overflow").asBoolean()) {
      return null;
    }
    if ("text_delta".equals(text(event, "kind"))) {
      String value = text(event, "text");
      return value.isEmpty() ? null : new ProviderStreamEvent.TextDelta(value);
    }
    var content = event.path("content");
    if ("reasoning".equals(text(event, "kind")) && "text".equals(text(content, "kind"))) {
      String value = text(content, "text");
      return value.isEmpty() ? null : new ProviderStreamEvent.ThinkingDelta(value);
    }
    return null;
  }

  /** The committed prefix used to rehydrate a lossy realtime stream after reconnect. */
  public static List<AgentMessageContent> outputContents(String checkpoint) {
    var projection = parseProjection(checkpoint);
    var contents = new ArrayList<AgentMessageContent>();
    String thinking = text(projection, "thinking");
    if (!thinking.isEmpty()) {
      contents.add(new ThinkingMessageContent(thinking));
    }
    String text = text(projection, "text");
    if (!text.isEmpty()) {
      contents.add(new TextMessageContent(text));
    }
    return List.copyOf(contents);
  }

  private static void toolEvent(ObjectNode projection, JsonNode event) {
    String id = text(event, "callId");
    if (id.isBlank()) {
      return;
    }
    var calls = (ObjectNode) projection.get("calls");
    if (calls == null) {
      calls = projection.putObject("calls");
    }
    String kind = text(event, "kind");
    if (kind.equals("tool_call_started") && !text(event, "tool").isBlank()) {
      calls.putObject(id).put("tool", text(event, "tool")).put("input", text(event, "input"));
    } else if (calls.get(id) instanceof ObjectNode call) {
      if (kind.equals("tool_call_input")) {
        call.put("input", text(event, "input"));
      } else if (kind.equals("tool_call_ended")) {
        call.put("status", event.path("result").asString("unknown"));
        if (event.has("content")) {
          call.set("output", event.get("content"));
        }
        if (event.path("exitCode").isIntegralNumber()) {
          call.put("exitCode", event.get("exitCode").intValue());
        }
        if (event.path("fileChanges").isArray()) {
          call.set("changes", event.get("fileChanges"));
        }
      }
    }
  }

  private static List<NativeToolCall> nativeCalls(JsonNode projection) {
    List<NativeToolCall> calls = new ArrayList<>();
    for (var item : projection.path("calls").properties()) {
      var call = item.getValue();
      List<String> changes = new ArrayList<>();
      call.path("changes").forEach(change -> changes.add(change.toString()));
      calls.add(
          new NativeToolCall(
              text(call, "tool"),
              text(call, "input"),
              call.has("output") ? call.get("output").toString() : null,
              call.path("status").asString("unknown"),
              call.has("exitCode") ? call.get("exitCode").intValue() : null,
              changes));
    }
    return calls;
  }

  private static ModelUsage usage(JsonNode tokens) {
    long input = tokens.path("input").asLong(-1);
    long output = tokens.path("output").asLong(-1);
    long read = tokens.path("cacheRead").asLong(0);
    long write = tokens.path("cacheWrite").asLong(0);
    long reasoning = tokens.path("reasoning").asLong(-1);
    if (input < 0 || output < 0 || read < 0 || write < 0 || read > input || write > input - read) {
      return UNKNOWN_USAGE;
    }
    return new ModelUsage(
        input - read - write,
        output,
        read,
        write,
        Map.of(),
        reasoning < 0 || reasoning > output ? null : reasoning,
        null);
  }

  /** Maps a terminal A1 event and accumulated projection to Entries preceding TURN_END. */
  public static Result terminal(String projectionJson, String terminalJson, boolean historyGap) {
    ObjectNode projection = parseProjection(projectionJson);
    JsonNode terminal = parseObject(terminalJson, "terminalJson");
    String terminalType = text(terminal, "type");
    JsonNode outcome = terminal.get("outcome");
    String kind = outcome == null ? "" : text(outcome, "kind");
    String text = projection.path("text").asString("");

    if (historyGap || projection.path("overflow").asBoolean()) {
      return failed("HISTORY_GAP", "Local turn event history is incomplete.", "");
    }
    if ("turn_ended".equals(terminalType) && "completed".equals(kind)) {
      List<AgentMessageContent> contents = new ArrayList<>();
      String thinking = text(projection, "thinking");
      if (!thinking.isEmpty()) {
        contents.add(new ThinkingMessageContent(thinking));
      }
      contents.add(new TextMessageContent(text));
      MessagePayload assistant =
          new MessagePayload(
              new AgentMessage(AgentMessageRole.ASSISTANT, contents),
              new AssistantMessageMetadata(
                  GenerationStopReason.COMPLETE, usage(projection.path("tokens"))),
              null,
              null,
              nativeCalls(projection));
      return new Result("SUCCEEDED", List.of(assistant), TurnEndOutcome.COMPLETED, null);
    }
    if ("turn_ended".equals(terminalType) && "aborted".equals(kind)) {
      if (!text.isEmpty()) {
        return new Result(
            "CANCELLED",
            List.of(
                new AssistantAbortedPayload(
                    new AgentMessage(
                        AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text))))),
            TurnEndOutcome.CANCELLED,
            TurnEndReason.CANCELLED);
      }
      return new Result(
          "CANCELLED",
          List.of(
              new AssistantErrorPayload(
                  new AssistantError(AssistantError.CANCELLED_CODE, "The Local turn was aborted."),
                  null)),
          TurnEndOutcome.CANCELLED,
          TurnEndReason.CANCELLED);
    }

    String code = "LOCAL_TURN_FAILED";
    String message = "The Local turn failed.";
    if ("error".equals(terminalType)) {
      String suppliedCode = text(terminal, "code");
      if (!suppliedCode.isBlank()) {
        code = "LOCAL_TURN_ERROR";
      }
      String suppliedMessage = text(terminal, "message");
      if (!suppliedMessage.isBlank()) {
        message = suppliedMessage;
      } else if (!suppliedCode.isBlank()) {
        message = "The Local turn failed (" + suppliedCode + ").";
      }
    } else if (!kind.isBlank()) {
      message = "The Local turn ended with outcome: " + kind + ".";
    }
    return failed(code, message, text);
  }

  private static Result failed(String code, String message, String text) {
    String detail = text.isEmpty() ? message : message + " Partial output: " + text;
    return new Result(
        "FAILED",
        List.of(new AssistantErrorPayload(new AssistantError(code, detail), null)),
        TurnEndOutcome.FAILED,
        TurnEndReason.TURN_FAILED);
  }

  private static ObjectNode parseProjection(String json) {
    if (json == null) {
      return MAPPER.createObjectNode();
    }
    return (ObjectNode) parseObject(json, "projectionJson");
  }

  private static JsonNode parseObject(String json, String name) {
    try {
      JsonNode parsed = MAPPER.readTree(json);
      if (parsed == null || !parsed.isObject()) {
        throw new IllegalArgumentException(name + " must be a JSON object");
      }
      return parsed;
    } catch (JacksonException error) {
      throw new IllegalArgumentException(name + " must contain JSON", error);
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value != null && value.isString() ? value.asString() : "";
  }

  private static String write(JsonNode node) {
    try {
      return MAPPER.writeValueAsString(node);
    } catch (JacksonException error) {
      throw new IllegalArgumentException("cannot encode Local turn projection", error);
    }
  }

  public record Result(
      String status, List<EntryPayload> beforeEnd, TurnEndOutcome outcome, TurnEndReason reason) {
    public Result {
      beforeEnd = List.copyOf(beforeEnd);
    }
  }
}
