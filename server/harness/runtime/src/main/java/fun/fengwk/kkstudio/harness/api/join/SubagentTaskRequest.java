package fun.fengwk.kkstudio.harness.api.join;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
import fun.fengwk.kkstudio.harness.tool.ToolCall;

import java.util.Objects;

/**
 * Durable protocol value for a task delegation accepted by a subagent runner.
 *
 * <p>The invocation id is the stable identity for one task call. The runner must use it as an
 * idempotency key and return the same child Thread for retries of that call.
 *
 * @param invocationId current task Tool invocation ID (stable idempotency identity)
 * @param parentThreadId parent Thread ID that initiated the delegation
 * @param prompt complete task prompt (authoritative parent instruction)
 * @param subagentType target subagent name
 * @param maxTurns soft turn budget, or null to use the policy default
 * @param newChildThreadId reserved on the durable invocation for a new delegation
 * @param resumeThreadId existing child Thread ID to continue, or null for a new delegation
 */
public record SubagentTaskRequest(
    Long invocationId,
    Long parentThreadId,
    String prompt,
    String subagentType,
    Integer maxTurns,
    Long resumeThreadId,
    String title,
    String toolCallId,
    Long newChildThreadId) {

  public SubagentTaskRequest {
    if (invocationId != null && invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    if (parentThreadId != null && parentThreadId <= 0) {
      throw new IllegalArgumentException("parentThreadId must be positive");
    }
    if (resumeThreadId == null || title != null) {
      title = JobTitles.normalize(title);
    }
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    if (resumeThreadId == null
        && (newChildThreadId == null
            || newChildThreadId <= 0
            || newChildThreadId.equals(invocationId)
            || newChildThreadId.equals(parentThreadId))) {
      throw new IllegalArgumentException(
          "new task requires a separately allocated child Thread ID");
    }
    if (resumeThreadId != null && resumeThreadId <= 0) {
      throw new IllegalArgumentException("resumeThreadId must be positive");
    }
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
      ObjectMapper objectMapper,
      Long invocationId,
      Long parentThreadId,
      ToolCall call,
      Long newChildThreadId) {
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
    Long threadId = optionalId(node, "thread_id");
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
        call.id(),
        threadId == null ? newChildThreadId : null);
  }

  /**
   * Stable target child Thread identity: use the persisted candidate, or retain the resumed Thread.
   */
  public Long childThreadId() {
    return resumeThreadId == null ? newChildThreadId : resumeThreadId;
  }

  private static Long optionalId(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw new IllegalArgumentException(field + " must be a canonical positive decimal string");
    }
    try {
      return DecimalLongs.parsePositive(value.stringValue(), field);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(
          field + " must be a canonical positive decimal string", error);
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
