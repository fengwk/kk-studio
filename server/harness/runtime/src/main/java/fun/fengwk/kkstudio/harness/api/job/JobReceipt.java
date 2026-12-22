package fun.fengwk.kkstudio.harness.api.job;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** 一个后台任务的不可变终态回执；正文大小以 UTF-8 字节计。 */
public record JobReceipt(
    String jobId,
    JobKind kind,
    JobStatus status,
    String title,
    @Nullable String toolCallId,
    @Nullable String agent,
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
    if ((report != null && bytes(report) > 16 * 1024)
        || (error != null && bytes(error) > 16 * 1024)) {
      throw new IllegalArgumentException("report and error must each be at most 16 KiB UTF-8");
    }
  }

  private static int bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }
}
