package fun.fengwk.kkstudio.harness.api.generation;

import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Thread 当前 generation 的公共快照投影。
 *
 * <p>字段只承载稳定身份、生命周期状态、已完成的文本/思考片段与结构化错误；不包含 Driver 私有调用实体、底层 Provider 请求/响应、流式检查点或任何 Driver
 * 实现私有类型。底层协议与诊断细节仅保留在 Driver 私有状态中。
 */
public record GenerationProjection(
    Long generationId,
    Long turnStartEntryId,
    Long requestHeadEntryId,
    GenerationStatus status,
    int attempt,
    long sequence,
    List<AgentMessageContent> outputContents,
    AssistantError error,
    Long resultEntryId,
    Instant createdAt,
    Instant updatedAt,
    List<FailureProjection> failures,
    List<ActiveTool> activeTools) {

  public record ActiveTool(
      String toolCallId,
      String toolName,
      String rendererKey,
      String argumentsJson,
      ToolResultStatus status,
      String resultText,
      String detailsJson) {}

  public GenerationProjection(
      Long generationId,
      Long turnStartEntryId,
      Long requestHeadEntryId,
      GenerationStatus status,
      int attempt,
      long sequence,
      List<AgentMessageContent> outputContents,
      AssistantError error,
      Long resultEntryId,
      Instant createdAt,
      Instant updatedAt,
      List<FailureProjection> failures) {
    this(
        generationId,
        turnStartEntryId,
        requestHeadEntryId,
        status,
        attempt,
        sequence,
        outputContents,
        error,
        resultEntryId,
        createdAt,
        updatedAt,
        failures,
        List.of());
  }

  public GenerationProjection {
    if (generationId != null && generationId <= 0) {
      throw new IllegalArgumentException("generationId must be positive");
    }
    if (turnStartEntryId != null && turnStartEntryId <= 0) {
      throw new IllegalArgumentException("turnStartEntryId must be positive");
    }
    if (requestHeadEntryId != null && requestHeadEntryId <= 0) {
      throw new IllegalArgumentException("requestHeadEntryId must be positive");
    }
    if (resultEntryId != null && resultEntryId <= 0) {
      throw new IllegalArgumentException("resultEntryId must be positive");
    }
    generationId = Objects.requireNonNull(generationId, "generationId");
    turnStartEntryId = Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    requestHeadEntryId = Objects.requireNonNull(requestHeadEntryId, "requestHeadEntryId");
    status = Objects.requireNonNull(status, "status");
    if (attempt < 0) {
      throw new IllegalArgumentException("attempt must not be negative");
    }
    if (sequence < 0) {
      throw new IllegalArgumentException("sequence must not be negative");
    }
    outputContents = List.copyOf(Objects.requireNonNull(outputContents, "outputContents"));
    createdAt = Objects.requireNonNull(createdAt, "createdAt");
    updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
    activeTools = List.copyOf(activeTools);
    failures = List.copyOf(Objects.requireNonNull(failures, "failures"));
  }
}
