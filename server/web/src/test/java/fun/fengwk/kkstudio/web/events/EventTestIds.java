package fun.fengwk.kkstudio.web.events;

import java.util.concurrent.atomic.AtomicLong;

final class EventTestIds {
  private static final AtomicLong IDS = new AtomicLong(9007199254740992L);

  private EventTestIds() {}

  static Long nextId() {
    return IDS.incrementAndGet();
  }
}
