package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRun;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunPage;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTrigger;

import java.util.Set;

/** Web 定时任务 DTO 与定时任务领域模型之间的映射；输入默认值只在接纳边界应用一次。 */
final class ScheduleMappings {
  static final int DEFAULT_CATCH_UP_MINUTES = 10;

  private ScheduleMappings() {}

  static ScheduleTrigger acceptTrigger(ScheduleTriggerDTO input) {
    if (input == null || input.type() == null) {
      throw ChatSpaceScheduleRules.invalid();
    }
    return new ScheduleTrigger(
        input.type(),
        input.frequency(),
        input.localDate(),
        input.time(),
        input.weekday(),
        input.minute(),
        input.cron(),
        input.catchUpMinutes() == null ? DEFAULT_CATCH_UP_MINUTES : input.catchUpMinutes());
  }

  static ScheduleTarget target(ChatSpaceScheduleTargetDTO input) {
    return input == null
        ? null
        : new ScheduleTarget(
            input.type(),
            input.threadId(),
            input.groupId(),
            input.environmentId(),
            input.cwd(),
            input.workspaceMode());
  }

  static ScheduleTriggerDTO triggerDto(ScheduleTrigger trigger) {
    return new ScheduleTriggerDTO(
        trigger.type(),
        trigger.frequency(),
        trigger.localDate(),
        trigger.time(),
        trigger.weekday(),
        trigger.minute(),
        trigger.cron(),
        trigger.catchUpMinutes());
  }

  static ChatSpaceScheduleTargetDTO targetDto(ScheduleTarget target) {
    return target == null
        ? null
        : new ChatSpaceScheduleTargetDTO(
            target.type(),
            target.threadId(),
            target.groupId(),
            target.environmentId(),
            target.cwd(),
            target.workspaceMode());
  }

  static ChatSpaceScheduleDTO toDto(ScheduleDefinition schedule) {
    return new ChatSpaceScheduleDTO(
        schedule.id(),
        schedule.chatSpaceId(),
        schedule.title(),
        schedule.message(),
        schedule.enabled(),
        triggerDto(schedule.trigger()),
        schedule.timeZone(),
        schedule.ownerUserId(),
        schedule.agentId(),
        targetDto(schedule.target()),
        schedule.nextDueAt(),
        schedule.version());
  }

  static ChatSpaceScheduleRunDTO toDto(ScheduleRun run) {
    return toDto(run, run.outputThreadId());
  }

  private static ChatSpaceScheduleRunDTO toDto(ScheduleRun run, @Nullable Long outputThreadId) {
    return new ChatSpaceScheduleRunDTO(
        run.id(),
        run.scheduledAt(),
        run.startedAt(),
        run.actorUserId(),
        run.outcome(),
        run.reason(),
        outputThreadId);
  }

  static ChatSpaceScheduleRunPageDTO toDto(ScheduleRunPage page, Set<Long> visibleOutputs) {
    return new ChatSpaceScheduleRunPageDTO(
        page.items().stream()
            .map(
                run -> {
                  Long output = run.outputThreadId();
                  return toDto(
                      run, output != null && visibleOutputs.contains(output) ? output : null);
                })
            .toList(),
        page.olderCursor());
  }
}
