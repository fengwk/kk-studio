package fun.fengwk.kkstudio.studio.dto;

public record ScheduleDraftDTO(
    String title,
    String message,
    Boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    Long agentId,
    ScheduleTargetDTO target) {}
