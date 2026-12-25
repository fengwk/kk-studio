package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.session.Names;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.UUID;

/** Validation, timing and change notification rules shared by schedule management and execution. */
final class ChatSpaceScheduleRules {
  static final String WORK_TYPE = "SCHEDULE";

  private ChatSpaceScheduleRules() {}

  static @Nullable Instant next(ScheduleTriggerDTO trigger, String zone, Instant after) {
    try {
      return ScheduleTiming.next(trigger, zone, after, 1).stream().findFirst().orElse(null);
    } catch (DateTimeException | IllegalArgumentException error) {
      throw invalid();
    }
  }

  static Instant requireNext(@Nullable Instant time) {
    if (time == null) {
      throw invalid();
    }
    return time;
  }

  static String title(String value) {
    if (value == null
        || value.isBlank()
        || value.strip().length() > 256
        || value.chars().anyMatch(Character::isISOControl)) {
      throw invalid();
    }
    try {
      return Names.normalize(value);
    } catch (IllegalArgumentException malformed) {
      throw invalid();
    }
  }

  static void requireVersion(ChatSpaceScheduleDTO schedule, long expected) {
    if (schedule.version() != expected) {
      throw DomainException.versionConflict("schedule", expected, schedule.version());
    }
  }

  static void requireOwner(UUID actor, ChatSpaceScheduleDTO schedule) {
    if (!actor.equals(schedule.ownerUserId())) {
      throw DomainException.forbidden(
          "SCHEDULE_OWNER_REQUIRED", "Only the schedule owner may change it");
    }
  }

  static void changed(NotificationBus notifications, UUID spaceId) {
    notifications.publish(ChatSpaceService.CHANGED_TOPIC, spaceId.toString());
  }

  static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }

  static DomainException invalid() {
    return DomainException.validationReason("INVALID_SCHEDULE", "Invalid schedule configuration");
  }
}
