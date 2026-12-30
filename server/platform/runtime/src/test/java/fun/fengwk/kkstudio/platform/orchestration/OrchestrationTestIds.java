package fun.fengwk.kkstudio.platform.orchestration;

import java.util.concurrent.atomic.AtomicLong;

public final class OrchestrationTestIds {
  private static final AtomicLong IDS = new AtomicLong(10_000);

  private OrchestrationTestIds() {}

  public static Long nextId() {
    return IDS.incrementAndGet();
  }
}
