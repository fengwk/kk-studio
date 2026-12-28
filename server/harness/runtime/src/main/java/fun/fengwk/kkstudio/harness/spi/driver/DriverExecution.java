package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.job.JobView;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Driver 私有的存活执行。turnStartEntryId 指向运行首个 TURN_START，执行身份仅从该历史条目解析。 waiting
 * 表示没有进行中的步骤、只剩后台任务；executionId 是 Driver 运行 ID，而非执行身份 controlId。
 */
public record DriverExecution(
    UUID executionId, UUID turnStartEntryId, boolean waiting, List<JobView> jobs) {
  public DriverExecution {
    Objects.requireNonNull(executionId, "executionId");
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    jobs = List.copyOf(jobs);
  }
}
