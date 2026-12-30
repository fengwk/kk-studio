package fun.fengwk.kkstudio.chatspace.dto;

public record ChatSpaceScheduleDraftDTO(
    String title,
    String message,
    Boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    Long agentId,
    ChatSpaceScheduleTargetDTO target) {}
