package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A subagent run by a native Local program. {@code parentId} names another subagent of the same
 * run; {@code incomplete} means some of its content was not kept.
 */
public record LocalSubagentDTO(
    String runId,
    String subagentId,
    @Nullable String parentId,
    @Nullable String toolCallId,
    @Nullable String title,
    Status status,
    boolean incomplete,
    Instant createdAt,
    @Nullable Instant endedAt) {
  public enum Status {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    UNKNOWN
  }
}
