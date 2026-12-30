package fun.fengwk.kkstudio.work;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.work.WorkState;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** {@code durable_work} 一行的只读快照：target 身份加共享调度状态。 */
public record DurableWork(Long targetId, WorkState state) {

  public DurableWork {
    targetId = DecimalLongs.requirePositive(targetId, "targetId");
    state = Objects.requireNonNull(state, "state");
  }

  public Instant availableAt() {
    return state.availableAt();
  }

  public long wakeVersion() {
    return state.wakeVersion();
  }

  public UUID leaseToken() {
    return state.leaseToken();
  }
}
