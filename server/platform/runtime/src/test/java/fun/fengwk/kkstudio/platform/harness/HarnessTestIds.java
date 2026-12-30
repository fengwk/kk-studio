package fun.fengwk.kkstudio.platform.harness;

import java.util.concurrent.atomic.AtomicLong;

public final class HarnessTestIds {
  private static final AtomicLong IDS = new AtomicLong(100_000);

  private HarnessTestIds() {}

  public static Long nextTestId() {
    return IDS.incrementAndGet();
  }
}
