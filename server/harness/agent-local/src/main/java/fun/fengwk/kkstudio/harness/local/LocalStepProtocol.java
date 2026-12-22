package fun.fengwk.kkstudio.harness.local;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Bridge v5 envelope validation and deterministic tool invocation identity. */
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
  public static JsonNode parseEnvelope(String json) {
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
