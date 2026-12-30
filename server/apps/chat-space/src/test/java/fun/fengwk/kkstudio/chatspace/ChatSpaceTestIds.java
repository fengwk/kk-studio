package fun.fengwk.kkstudio.chatspace;

import java.util.concurrent.atomic.AtomicLong;

public final class ChatSpaceTestIds {
  private static final AtomicLong NEXT = new AtomicLong(9_007_199_254_740_993L);

  private ChatSpaceTestIds() {}

  public static Long nextId() {
    return NEXT.getAndIncrement();
  }
}
