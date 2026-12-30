package fun.fengwk.kkstudio.studio.dto;

public record ChatSpaceScheduleDraftDTO(
    String title,
    String message,
    Boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    Long agentId,
    ChatSpaceScheduleTargetDTO target) {}
