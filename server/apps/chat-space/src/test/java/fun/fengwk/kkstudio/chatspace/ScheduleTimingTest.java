package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTrigger;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

class ScheduleTimingTest {
  @Test
  void skipsSpringGapAndUsesFirstFallOverlap() {
    ScheduleTrigger trigger =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.DAILY,
            null,
            "02:30",
            null,
            null,
            null,
            10);
    String zone = "Europe/Paris";
    Instant spring =
        ScheduleTiming.next(trigger, zone, Instant.parse("2024-03-30T02:00:00Z")).orElseThrow();
    assertEquals(Instant.parse("2024-04-01T00:30:00Z"), spring);
    assertEquals(
        Instant.parse("2024-04-02T00:30:00Z"),
        ScheduleTiming.next(trigger, zone, spring).orElseThrow());

    Instant fall =
        ScheduleTiming.next(trigger, zone, Instant.parse("2024-10-26T02:00:00Z")).orElseThrow();
    assertEquals(Instant.parse("2024-10-27T00:30:00Z"), fall);
    assertEquals(
        Instant.parse("2024-10-28T01:30:00Z"),
        ScheduleTiming.next(trigger, zone, fall).orElseThrow());
  }

  @Test
  void onlyCatchesUpTheLatestOccurrenceInTheGraceWindow() {
    var trigger =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "*/5 * * * *",
            10);
    var now = Instant.parse("2024-01-01T10:09:00Z");
    assertEquals(
        Instant.parse("2024-01-01T10:05:00Z"),
        ScheduleTiming.previous(trigger, "UTC", now).orElseThrow());

    var once =
        new ScheduleTrigger(
            ScheduleTriggerType.ONCE, null, "2024-01-01", "09:59", null, null, null, 10);
    assertEquals(
        Instant.parse("2024-01-01T09:59:00Z"),
        ScheduleTiming.previous(once, "UTC", now).orElseThrow());
    assertEquals(true, ScheduleTiming.previous(once, "UTC", now.plusMillis(1)).isEmpty());
  }

  @Test
  void appliesExplicitTenMinuteWindowAndMinuteBoundaryCapacity() {
    var defaultWindow =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "0 10 * * *",
            10);
    var now = Instant.parse("2024-01-02T10:09:59Z");
    assertEquals(
        Instant.parse("2024-01-02T10:00:00Z"),
        ScheduleTiming.previous(defaultWindow, "UTC", now).orElseThrow());

    var disabled =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            0);
    assertEquals(now.minusSeconds(59), ScheduleTiming.previous(disabled, "UTC", now).orElseThrow());

    var maximum =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            1440);
    assertEquals(
        Instant.parse("2024-01-02T00:00:00Z"),
        ScheduleTiming.previous(maximum, "UTC", Instant.parse("2024-01-02T00:00:00Z"))
            .orElseThrow());
  }

  private static ScheduleTrigger cron(String expression, int minutes) {
    return new ScheduleTrigger(
        ScheduleTriggerType.REPEAT,
        ScheduleTriggerFrequency.CRON,
        null,
        null,
        null,
        null,
        expression,
        minutes);
  }

  @Test
  @Timeout(5)
  void boundsGapOnlySearchAndFindsSparseDates() {
    var start = Instant.parse("2026-01-01T00:00:00Z");
    String zone = "America/New_York";
    for (String expression : List.of("30 2 * 3 SUN#2", "* 2 * 3 SUN#2")) {
      assertEquals(Optional.empty(), ScheduleTiming.next(cron(expression, 0), zone, start));
    }
    assertEquals(
        Optional.of(Instant.parse("2026-03-08T07:30:00Z")),
        ScheduleTiming.next(cron("30 3 * 3 SUN#2", 0), zone, start));
    assertEquals(
        Optional.of(Instant.parse("2052-02-29T00:00:00Z")),
        ScheduleTiming.next(cron("0 0 29 2 THU", 0), "UTC", start));
    var yearly = cron("30 3 1 1 *", 1440);
    assertEquals(true, ScheduleTiming.previous(yearly, "UTC", start).isEmpty());
    assertEquals(
        start.plusSeconds(12600),
        ScheduleTiming.previous(yearly, "UTC", start.plusSeconds(86400)).orElseThrow());
  }

  @Test
  void comparesInstantsAcrossFallOverlap() {
    String zone = "America/New_York";
    var second = Instant.parse("2026-11-01T06:15:00Z");
    assertEquals(
        Instant.parse("2026-11-01T05:45:00Z"),
        ScheduleTiming.previous(cron("45 1 * * *", 30), zone, second).orElseThrow());
    assertEquals(true, ScheduleTiming.previous(cron("* * * * *", 0), zone, second).isEmpty());
    assertEquals(
        Optional.of(Instant.parse("2026-11-01T07:00:00Z")),
        ScheduleTiming.next(cron("* * * * *", 0), zone, second));
  }

  @Test
  void zeroAllowsOnlyTheScheduledMinuteAndPositiveWindowsKeepExactBounds() {
    var tick = Instant.parse("2026-01-01T09:00:00Z");
    for (int minutes : List.of(0, 1)) {
      var once =
          new ScheduleTrigger(
              ScheduleTriggerType.ONCE, null, "2026-01-01", "09:00", null, null, null, minutes);
      for (var trigger : List.of(once, cron("0 9 * * *", minutes))) {
        for (long delay : List.of(0L, 1L, 1000L, 59999L)) {
          assertEquals(
              tick, ScheduleTiming.previous(trigger, "UTC", tick.plusMillis(delay)).orElseThrow());
        }
        assertEquals(
            minutes == 1,
            ScheduleTiming.previous(trigger, "UTC", tick.plusSeconds(60)).isPresent());
        assertEquals(
            true, ScheduleTiming.previous(trigger, "UTC", tick.plusMillis(60001)).isEmpty());
      }
    }
  }

  @Test
  void rejectsCatchUpWindowsOutsideOneDay() {
    var belowMinimum =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            -1);
    var aboveMaximum =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            1441);
    assertThrows(
        IllegalArgumentException.class,
        () -> ScheduleTiming.next(belowMinimum, "UTC", Instant.EPOCH));
    assertThrows(
        IllegalArgumentException.class,
        () -> ScheduleTiming.next(aboveMaximum, "UTC", Instant.EPOCH));
  }

  @Test
  void rejectsFieldsThatDoNotBelongToTheTrigger() {
    var bad =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.HOURLY,
            null,
            "08:00",
            null,
            0,
            null,
            10);
    assertThrows(
        IllegalArgumentException.class, () -> ScheduleTiming.next(bad, "UTC", Instant.EPOCH));
  }
}
