package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.studio.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRun;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRunPage;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTrigger;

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

  static ChatSpaceScheduleTargetDTO targetDto(ScheduleTarget target, Long spaceId) {
    return target == null
        ? null
        : new ChatSpaceScheduleTargetDTO(
            target.type(),
            target.threadId() == null ? spaceId : null,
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
        targetDto(schedule.target(), schedule.chatSpaceId()),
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
