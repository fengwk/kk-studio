package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.studio.dto.ScheduleDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleRunDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleRunPageDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleTargetDTO;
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
      throw ScheduleRules.invalid();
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

  static ScheduleTarget target(ScheduleTargetDTO input) {
    return input == null
        ? null
        : new ScheduleTarget(
            input.type(),
            input.threadId(),
            input.folderId(),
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

  static ScheduleTargetDTO targetDto(ScheduleTarget target, Long spaceId) {
    return target == null
        ? null
        : new ScheduleTargetDTO(
            target.type(),
            target.threadId() == null ? spaceId : null,
            target.threadId(),
            target.folderId(),
            target.environmentId(),
            target.cwd(),
            target.workspaceMode());
  }

  static ScheduleDTO toDto(ScheduleDefinition schedule) {
    return new ScheduleDTO(
        schedule.id(),
        schedule.spaceId(),
        schedule.title(),
        schedule.message(),
        schedule.enabled(),
        triggerDto(schedule.trigger()),
        schedule.timeZone(),
        schedule.ownerUserId(),
        schedule.agentId(),
        targetDto(schedule.target(), schedule.spaceId()),
        schedule.nextDueAt(),
        schedule.version());
  }

  static ScheduleRunDTO toDto(ScheduleRun run) {
    return toDto(run, run.outputThreadId());
  }

  private static ScheduleRunDTO toDto(ScheduleRun run, @Nullable Long outputThreadId) {
    return new ScheduleRunDTO(
        run.id(),
        run.scheduledAt(),
        run.startedAt(),
        run.actorUserId(),
        run.outcome(),
        run.reason(),
        outputThreadId);
  }

  static ScheduleRunPageDTO toDto(ScheduleRunPage page, Set<Long> visibleOutputs) {
    return new ScheduleRunPageDTO(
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
