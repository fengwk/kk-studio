package fun.fengwk.kkstudio.platform.account;

import fun.fengwk.kkstudio.common.id.IdGenerator;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class TestIds {
  private static final AtomicLong NEXT = new AtomicLong(10_000);

  private TestIds() {}

  public static Long id(long n) {
    return n;
  }

  public static UUID key(long n) {
    return new UUID(0, n);
  }

  public static Long next() {
    return NEXT.incrementAndGet();
  }

  public static IdGenerator generator() {
    return TestIds::next;
  }
}
