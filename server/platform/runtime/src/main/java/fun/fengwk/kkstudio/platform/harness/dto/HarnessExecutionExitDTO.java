package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;

import java.time.Instant;

/** 一个具体执行代次尚未确认退出的最小投影。 */
@Data
public class HarnessExecutionExitDTO {

  /** 具体执行代次：canonical UUID string。 */
  private String executionId;

  /** 执行种类。 */
  private ExecutionExitKind kind;

  /** 登记时间（UTC Instant）。 */
  private Instant registeredAt;

  /** 关联的控制目标；未冻结身份时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String controlId;

  /** 原 Actor；未冻结身份时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String actorId;

  /** 目标 Thread 当前版本；不是放弃授权。 */
  private long expectedVersion;
}
