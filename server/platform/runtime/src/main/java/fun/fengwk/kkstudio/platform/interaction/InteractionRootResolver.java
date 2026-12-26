package fun.fengwk.kkstudio.platform.interaction;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;

import java.util.Objects;
import java.util.UUID;

/** 统一交互的窄共用根解析：沿来源 Thread 的不可变祖先链定位真实执行根。 */
final class InteractionRootResolver {

  private final HarnessRuntime runtime;

  InteractionRootResolver(HarnessRuntime runtime) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
  }

  /** 返回来源 Thread 的真实执行根；不存在抛 not-found。 */
  UUID requireRootId(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return runtime
        .findRootThreadId(threadId)
        .orElseThrow(
            () -> DomainException.notFound("thread", "thread " + threadId + " does not exist"));
  }
}
