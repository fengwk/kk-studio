package fun.fengwk.kkstudio.harness.api.job;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** 一个后台任务的不可变终态回执；report 在 COMPLETED 时是完整报告，其余状态是部分结果。 */
public record JobReceipt(
    String jobId,
    JobKind kind,
    JobStatus status,
    String title,
    @Nullable String toolCallId,
    @Nullable UUID childThreadId,
    @Nullable String report,
    @Nullable String error) {

  public JobReceipt {
    if (jobId == null || jobId.isBlank() || bytes(jobId) > 256) {
      throw new IllegalArgumentException("jobId must be nonblank and at most 256 UTF-8 bytes");
    }
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(status, "status");
    if (!status.isTerminal()) {
      throw new IllegalArgumentException("A job receipt requires a terminal status");
    }
    if (title == null || title.isBlank() || title.length() > 200) {
      throw new IllegalArgumentException("title must be nonblank and at most 200 characters");
    }
  }

  private static int bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }
}
