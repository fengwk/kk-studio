package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;

/**
 * Thread stop 请求。
 *
 * <p>{@code stopRequestId} 是稳定幂等键；{@code expectedVersion} 是 exact version CAS cursor， 读取自最新 {@link
 * HarnessThreadDTO}。
 */
@Data
public class HarnessThreadStopDTO {
  /** 必填控制目标 ID（canonical UUID string）。 */
  private String controlId;

  /** 必填稳定幂等键（canonical UUID string）：同一 stop 请求重放返回既有结果。 */
  private String stopRequestId;

  /** 必填 exact version CAS 游标：strict non-negative integer，读取自最新 {@link HarnessThreadDTO}。 */
  private Long expectedVersion;
}
