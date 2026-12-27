package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.support.CronExpression;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTrigger;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

final class ScheduleTiming {
  private ScheduleTiming() {}

  /** Enumerate local minutes first: gaps have no instant, overlaps use the earlier instant. */
  static Optional<Instant> next(ScheduleTrigger trigger, String zone, Instant after) {
    return search(trigger, zone, after, null);
  }

  static Optional<Instant> previous(ScheduleTrigger trigger, String zone, Instant at) {
    int minutes = catchUpMinutes(trigger);
    Instant start =
        minutes == 0 ? at.truncatedTo(ChronoUnit.MINUTES) : at.minus(Duration.ofMinutes(minutes));
    return search(trigger, zone, start.minusNanos(1), at);
  }

  // With an upper bound keep only the latest match in (after, through].
  private static Optional<Instant> search(
      ScheduleTrigger trigger, String zone, Instant after, @Nullable Instant through) {
    require(
        trigger != null
            && trigger.type() != null
            && zone != null
            && ZoneId.getAvailableZoneIds().contains(zone));
    ZoneId zoneId = ZoneId.of(zone);
    catchUpMinutes(trigger);
    if (trigger.type() == ScheduleTriggerType.ONCE) {
      require(
          trigger.localDate() != null
              && trigger.frequency() == null
              && trigger.weekday() == null
              && trigger.minute() == null
              && trigger.cron() == null);
      return instant(LocalDate.parse(trigger.localDate()).atTime(time(trigger.time())), zoneId)
          .filter(value -> value.isAfter(after) && (through == null || !value.isAfter(through)));
    }
    CronExpression cron = repeat(trigger);
    Instant latest = null;
    LocalDateTime cursor = LocalDateTime.ofInstant(after, zoneId);
    var rules = zoneId.getRules();
    var transitions = rules.getTransitions();
    // After explicit transitions, weekdays, leap days and annual zone rules repeat every 400 years.
    int stableYear =
        transitions.isEmpty()
            ? cursor.getYear()
            : Math.max(cursor.getYear(), transitions.getLast().getDateTimeAfter().getYear() + 1);
    int lastYear = stableYear + 400;
    while ((cursor = cron.next(cursor)) != null && cursor.getYear() <= lastYear) {
      var transition = rules.getTransition(cursor);
      if (transition != null && transition.isGap()) {
        if (through != null && transition.getInstant().isAfter(through)) {
          break;
        }
        cursor = transition.getDateTimeAfter().minusNanos(1);
        continue;
      }
      Instant candidate = cursor.atZone(zoneId).toInstant();
      if (through != null && candidate.isAfter(through)) {
        break;
      }
      if (!candidate.isAfter(after)) {
        // The cursor started in the second copy of an overlap. Skip its remaining duplicates.
        if (transition != null) {
          cursor = transition.getDateTimeBefore().minusNanos(1);
        }
        continue;
      }
      if (through == null) {
        return Optional.of(candidate);
      }
      latest = candidate;
    }
    return Optional.ofNullable(latest);
  }

  private static int catchUpMinutes(ScheduleTrigger trigger) {
    int catchUpMinutes = trigger.catchUpMinutes();
    require(catchUpMinutes >= 0 && catchUpMinutes <= 1440);
    return catchUpMinutes;
  }

  private static Optional<Instant> instant(LocalDateTime local, ZoneId zone) {
    return zone.getRules().getValidOffsets(local).stream().findFirst().map(local::toInstant);
  }

  private static CronExpression repeat(ScheduleTrigger t) {
    ScheduleTriggerFrequency f = t.frequency();
    require(
        f != null
            && t.localDate() == null
            && (t.time() != null)
                == (f != ScheduleTriggerFrequency.HOURLY && f != ScheduleTriggerFrequency.CRON)
            && (t.weekday() != null) == (f == ScheduleTriggerFrequency.WEEKLY)
            && (t.minute() != null) == (f == ScheduleTriggerFrequency.HOURLY)
            && (t.cron() != null) == (f == ScheduleTriggerFrequency.CRON));
    if (f == ScheduleTriggerFrequency.CRON) {
      String expression = t.cron().strip();
      require(expression.split("\\s+").length == 5);
      return CronExpression.parse("0 " + expression);
    }
    if (f == ScheduleTriggerFrequency.HOURLY) {
      return CronExpression.parse("0 " + t.minute() + " * * * *");
    }
    LocalTime time = time(t.time());
    String day =
        switch (f) {
          case WEEKLY -> Integer.toString(DayOfWeek.valueOf(t.weekday()).getValue() % 7);
          case WEEKDAYS -> "MON-FRI";
          default -> "*";
        };
    return CronExpression.parse("0 " + time.getMinute() + " " + time.getHour() + " * * " + day);
  }

  private static LocalTime time(String text) {
    require(text != null && text.matches("[0-9]{2}:[0-9]{2}"));
    return LocalTime.parse(text);
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new IllegalArgumentException("Invalid schedule trigger or time zone");
    }
  }
}
