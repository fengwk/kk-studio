package fun.fengwk.kkstudio.platform.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link ReadDeadline} 单元测试。
 *
 * <p>测试意图：读取预算一旦冻结就是绝对截止点 —— 剩余时间单调递减、到期后剩余为零且不可再作为请求预算。
 */
class ReadDeadlineTest {

  /** 测试意图：预算冻结后随单调时间递减，到期后 isExpired 为真、剩余时间夹紧为零。 */
  @Test
  void countsDownToExpiry() {
    AtomicLong now = new AtomicLong(100);
    ReadDeadline deadline = ReadDeadline.after(Duration.ofNanos(10), now::get);
    assertEquals(Duration.ofNanos(10), deadline.remaining());
    now.set(109);
    assertFalse(deadline.isExpired());
    assertEquals(Duration.ofNanos(1), deadline.remaining());
    now.incrementAndGet();
    assertTrue(deadline.isExpired());
    assertEquals(Duration.ZERO, deadline.remaining());
    assertEquals(0, deadline.remainingNanos());
    now.incrementAndGet();
    assertTrue(deadline.isExpired());
    assertEquals(Duration.ZERO, deadline.remaining());
    assertTrue(deadline.remainingNanos() <= 0L);
  }

  /** 测试意图：非正预算不是合法读取预算，必须立即拒绝而不是产生“永不到期”的截止点。 */
  @Test
  void rejectsNonPositiveBudget() {
    assertThrows(IllegalArgumentException.class, () -> ReadDeadline.after(Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> ReadDeadline.after(Duration.ofMillis(-1L)));
    assertThrows(NullPointerException.class, () -> ReadDeadline.after(null));
  }
}
