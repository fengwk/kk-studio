package fun.fengwk.kkstudio.studio;

import java.util.concurrent.atomic.AtomicLong;

public final class SpaceTestIds {
  private static final AtomicLong NEXT = new AtomicLong(9_007_199_254_740_993L);

  private SpaceTestIds() {}

  public static Long nextId() {
    return NEXT.getAndIncrement();
  }
}
