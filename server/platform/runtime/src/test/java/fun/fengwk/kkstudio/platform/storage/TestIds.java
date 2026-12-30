package fun.fengwk.kkstudio.platform.storage;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class TestIds {
  private static final AtomicLong IDS = new AtomicLong(100_000);

  private TestIds() {}

  public static Long id(long value) {
    return value;
  }

  public static UUID key(long value) {
    return new UUID(0, value);
  }

  public static long nextId() {
    return IDS.incrementAndGet();
  }
}
