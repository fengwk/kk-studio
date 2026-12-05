package fun.fengwk.kkstudio.chatspace.dto;

import java.util.UUID;

public record ChatSpaceScheduleDraftDTO(
    String title,
    String message,
    Boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    UUID agentId,
    ChatSpaceScheduleTargetDTO target) {}
