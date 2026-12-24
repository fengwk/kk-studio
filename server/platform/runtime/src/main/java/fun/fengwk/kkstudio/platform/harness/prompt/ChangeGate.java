package fun.fengwk.kkstudio.platform.harness.prompt;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 观察循环的信号门：计数信号并支持带超时的等待。
 *
 * <p>计数而非布尔位，保证「先 signal 后 wait」的 wake 不丢失；多个信号合并为一次唤醒，由调用方在唤醒后按计数差决定是否重读事实。{@link #awaitChange}
 * 只做限时睡眠，不读取任何 durable 事实；唤醒后是否重读 snapshot 完全由调用方依据计数差决定。
 *
 * <p>Platform 的 prompt 任务观察循环内部工具类，不对外承诺 API 稳定性。
 */
public final class ChangeGate {

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private long version;

  /** durable version / resync 唤醒。 */
  public void version() {
    lock.lock();
    try {
      version++;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  public State snapshot() {
    lock.lock();
    try {
      return new State(version);
    } finally {
      lock.unlock();
    }
  }

  /**
   * 等待计数相对 {@code since} 前进；返回 false 表示 timeoutNanos 内无信号（调用方按自家 deadline 结束）。
   *
   * <p>timeoutNanos 非正时只做一次立即检查（不等待）；计时用相对 elapsed（实际等待消耗的时间累减），无绝对 deadline，避免 nanoTime + timeout
   * 溢出；spurious wake 后按剩余时间继续等待，不 busy-loop。
   */
  public boolean awaitChange(State since, long timeoutNanos) throws InterruptedException {
    lock.lock();
    try {
      if (timeoutNanos <= 0L) {
        return changed(since);
      }
      long remaining = timeoutNanos;
      while (!changed(since)) {
        if (remaining <= 0) {
          return false;
        }
        remaining = changed.awaitNanos(remaining);
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  private boolean changed(State since) {
    return version != since.version;
  }

  public record State(long version) {}
}
