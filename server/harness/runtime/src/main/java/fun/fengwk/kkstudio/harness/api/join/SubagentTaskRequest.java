package fun.fengwk.kkstudio.harness.api.join;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
import fun.fengwk.kkstudio.harness.tool.ToolCall;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable protocol value for a task delegation accepted by a subagent runner.
 *
 * <p>The invocation id is the stable identity for one task call. The runner must use it as an
 * idempotency key and return the same child Thread for retries of that call.
 *
 * @param invocationId current task Tool invocation UUID (stable idempotency identity)
 * @param parentThreadId parent Thread UUID that initiated the delegation
 * @param prompt complete task prompt (authoritative parent instruction)
 * @param subagentType target subagent name
 * @param maxTurns soft turn budget, or null to use the policy default
 * @param resumeThreadId existing child Thread UUID to continue, or null for a new delegation
 */
public record SubagentTaskRequest(
    UUID invocationId,
    UUID parentThreadId,
    String prompt,
    String subagentType,
    Integer maxTurns,
    UUID resumeThreadId,
    String title,
    String toolCallId) {

  private static final String CHILD_THREAD_NAMESPACE = "kk-studio/harness/subagent/thread/";

  public SubagentTaskRequest {
    if (resumeThreadId == null || title != null) {
      title = JobTitles.normalize(title);
    }
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("prompt must not be blank");
    }
    if ((resumeThreadId == null && subagentType == null)
        || (subagentType != null && subagentType.isBlank())) {
      throw new IllegalArgumentException("subagentType must not be blank");
    }
    if (maxTurns != null && maxTurns <= 0) {
      throw new IllegalArgumentException("maxTurns must be positive when provided");
    }
  }

  /** Parse and validate the stable arguments carried by a task tool call. */
  public static SubagentTaskRequest parseArguments(
      ObjectMapper objectMapper, UUID invocationId, UUID parentThreadId, ToolCall call) {
    Objects.requireNonNull(objectMapper, "objectMapper");
    Objects.requireNonNull(call, "call");
    JsonNode value;
    try {
      value = objectMapper.readTree(call.argumentsJson() == null ? "{}" : call.argumentsJson());
    } catch (JacksonException error) {
      throw new IllegalArgumentException("task arguments are not valid JSON", error);
    }
    if (!(value instanceof ObjectNode node)) {
      throw new IllegalArgumentException("task arguments must be a JSON object");
    }
    UUID threadId = optionalUuid(node, "thread_id");
    String subagentType =
        threadId == null
            ? requiredText(node, "subagent_type")
            : optionalText(node, "subagent_type");
    String prompt = requiredText(node, "prompt");
    Integer maxTurns = null;
    JsonNode maxTurnsNode = node.get("max_turns");
    if (maxTurnsNode != null && !maxTurnsNode.isNull()) {
      if (!maxTurnsNode.isIntegralNumber() || !maxTurnsNode.canConvertToInt()) {
        throw new IllegalArgumentException("max_turns must be a positive integer");
      }
      maxTurns = maxTurnsNode.intValue();
      if (maxTurns < 1) {
        throw new IllegalArgumentException("max_turns must be a positive integer");
      }
    }
    return new SubagentTaskRequest(
        invocationId,
        parentThreadId,
        prompt,
        subagentType,
        maxTurns,
        threadId,
        threadId == null ? requiredText(node, "title") : optionalText(node, "title"),
        call.id());
  }

  /**
   * Stable target child Thread identity: derive fresh work from the invocation, or retain the
   * resumed Thread.
   */
  public UUID childThreadId() {
    return resumeThreadId == null
        ? UUID.nameUUIDFromBytes(
            (CHILD_THREAD_NAMESPACE + invocationId).getBytes(StandardCharsets.UTF_8))
        : resumeThreadId;
  }

  /**
   * Request fingerprint matching the durable Join; omitted and explicit maxTurns remain distinct.
   */
  public String requestHash() {
    MessageDigest digest = Sha256.newDigest();
    List<String> parts =
        List.of(
            parentThreadId.toString(),
            title == null ? "default-title" : "title:" + title,
            subagentType == null ? "original-agent" : "agent:" + subagentType,
            prompt,
            maxTurns == null ? "default" : "explicit:" + maxTurns,
            resumeThreadId == null ? "new" : "resume:" + resumeThreadId);
    for (String part : parts) {
      byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
      digest.update(
          new byte[] {
            (byte) (bytes.length >>> 24),
            (byte) (bytes.length >>> 16),
            (byte) (bytes.length >>> 8),
            (byte) bytes.length
          });
      digest.update(bytes);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static UUID optionalUuid(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw new IllegalArgumentException(field + " must be a canonical UUID string");
    }
    try {
      return Uuids.parseCanonical(value.stringValue(), field);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(field + " must be a canonical UUID string", error);
    }
  }

  private static String optionalText(ObjectNode node, String field) {
    return node.has(field) && !node.get(field).isNull() ? requiredText(node, field) : null;
  }

  private static String requiredText(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString() || value.stringValue().isBlank()) {
      throw new IllegalArgumentException(field + " is required");
    }
    String text = value.stringValue();
    if (field.equals("subagent_type")) {
      if (!text.equals(text.strip())) {
        throw new IllegalArgumentException("subagent_type must not contain surrounding whitespace");
      }
      return text;
    }
    return text.strip();
  }
}
