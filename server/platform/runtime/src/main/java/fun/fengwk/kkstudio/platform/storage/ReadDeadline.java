package fun.fengwk.kkstudio.platform.storage;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 受管资源读取的绝对截止时间。
 *
 * <p>截止时间在读取请求入口冻结一次，并向下传递到同一个读取的所有阶段（S3 请求超时、响应流看门狗、文本窗口扫描），因此 "30 秒" 是包括 S3 getObject
 * 握手与响应体消费在内的总预算，而不是每一阶段各自重置的预算。同步 getObject 的 {@code apiCallTimeout} 只覆盖到响应头返回、socket
 * 超时只在空闲时生效，所以读取边界必须持有这样一个冻结的绝对截止点。
 *
 * @author fengwk
 */
public final class ReadDeadline {

  private final long deadlineNanos;

  private final LongSupplier nanoTime;

  private ReadDeadline(long deadlineNanos, LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
    this.deadlineNanos = deadlineNanos;
  }

  /**
   * 从现在起冻结一个读取预算。
   *
   * @param budget 预算，必须为正
   */
  public static ReadDeadline after(Duration budget) {
    return after(budget, System::nanoTime);
  }

  static ReadDeadline after(Duration budget, LongSupplier nanoTime) {
    Objects.requireNonNull(budget, "budget");
    if (budget.isNegative() || budget.isZero()) {
      throw new IllegalArgumentException("budget must be positive");
    }
    return new ReadDeadline(nanoTime.getAsLong() + budget.toNanos(), nanoTime);
  }

  /** 返回两个截止时间中更早的一个。 */
  public static ReadDeadline earlierOf(ReadDeadline first, ReadDeadline second) {
    Objects.requireNonNull(first, "first");
    Objects.requireNonNull(second, "second");
    return first.deadlineNanos - second.deadlineNanos <= 0L ? first : second;
  }

  /** 剩余预算；已到期时返回零，不会为负数。 */
  public Duration remaining() {
    long remainingNanos = remainingNanos();
    return remainingNanos > 0L ? Duration.ofNanos(remainingNanos) : Duration.ZERO;
  }

  public long remainingNanos() {
    return deadlineNanos - nanoTime.getAsLong();
  }

  public boolean isExpired() {
    return remainingNanos() <= 0L;
  }
}
