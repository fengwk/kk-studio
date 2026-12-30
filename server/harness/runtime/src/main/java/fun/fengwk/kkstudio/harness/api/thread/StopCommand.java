package fun.fengwk.kkstudio.harness.api.thread;

import java.util.Objects;
import java.util.UUID;

/**
 * 不可变的 Stop 请求。
 *
 * <p>{@code stopRequestId} 是客户端生成的幂等键。持久回执按 {@code (threadId, stopRequestId)} 界定作用域：同一 raw id 可在不同
 * Thread 上独立使用，绝不在 Thread 之间产生别名冲突。
 */
public record StopCommand(Long threadId, UUID stopRequestId, long expectedVersion) {

  public StopCommand {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    if (expectedVersion < 0) {
      throw new IllegalArgumentException("expectedVersion must not be negative");
    }
  }
}
