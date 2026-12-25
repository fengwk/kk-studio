package fun.fengwk.kkstudio.plugin.opencli;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 只随休眠推进的时钟：等待时限不依赖真实时间。 */
final class ManualClock extends Clock {

  static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

  private Instant now = START;

  void sleep(long millis) {
    now = now.plusMillis(millis);
  }

  @Override
  public Instant instant() {
    return now;
  }

  @Override
  public ZoneId getZone() {
    return ZoneOffset.UTC;
  }

  @Override
  public Clock withZone(ZoneId zone) {
    throw new UnsupportedOperationException();
  }
}
