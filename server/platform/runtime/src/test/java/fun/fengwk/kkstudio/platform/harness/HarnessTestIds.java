package fun.fengwk.kkstudio.platform.harness;

import java.util.concurrent.atomic.AtomicLong;

public final class HarnessTestIds {
  // PostgreSQL Store fixtures allocate in their own ranges starting at 1 and 100_000.
  private static final AtomicLong IDS = new AtomicLong(1_000_000);

  private HarnessTestIds() {}

  public static Long nextTestId() {
    return IDS.incrementAndGet();
  }
}
