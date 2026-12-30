package fun.fengwk.kkstudio.harness.api.thread;

import java.util.Objects;

/**
 * 不可变的直接 YOLO 控制请求：只切换执行根自身的 {@code ENABLE}/{@code DISABLE}。它是单字段幂等策略，不携带完整 Thread version 的 CAS
 * cursor；对子代理调用会被拒绝。
 */
public record SetThreadYoloCommand(Long threadId, boolean enabled) {

  public SetThreadYoloCommand {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
  }
}
