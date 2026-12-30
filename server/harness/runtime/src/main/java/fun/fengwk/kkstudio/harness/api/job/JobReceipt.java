package fun.fengwk.kkstudio.harness.api.job;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 一个后台任务的不可变终态回执；report 在 COMPLETED 时是完整报告，其余状态是部分结果。 请求过取消时 {@code cancelReason} 记录首次取消原因（UNKNOWN
 * 表示取消后仍未确认停止）。
 */
public record JobReceipt(
    String jobId,
    JobKind kind,
    JobStatus status,
    String title,
    @Nullable String toolCallId,
    @Nullable Long childThreadId,
    @Nullable String report,
    @Nullable String error,
    @Nullable JobCancelReason cancelReason,
    JobSource source) {

  public JobReceipt {
    if (childThreadId != null && childThreadId <= 0) {
      throw new IllegalArgumentException("childThreadId must be positive");
    }
    if (jobId == null || jobId.isBlank() || bytes(jobId) > 256) {
      throw new IllegalArgumentException("jobId must be nonblank and at most 256 UTF-8 bytes");
    }
    Objects.requireNonNull(source, "source");
    if (source == JobSource.KK) {
      DecimalLongs.parsePositive(jobId, "jobId");
    }
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(status, "status");
    if (!status.isTerminal()) {
      throw new IllegalArgumentException("A job receipt requires a terminal status");
    }
    JobTitles.requireTitle(title);
    if (cancelReason != null && status != JobStatus.CANCELLED && status != JobStatus.UNKNOWN) {
      throw new IllegalArgumentException("cancelReason requires CANCELLED or UNKNOWN status");
    }
  }

  private static int bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }
}
