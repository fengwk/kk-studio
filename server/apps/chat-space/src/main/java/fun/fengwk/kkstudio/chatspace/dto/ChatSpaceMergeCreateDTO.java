package fun.fengwk.kkstudio.chatspace.dto;

public record ChatSpaceMergeCreateDTO(
    Long sourceThreadId, Long sourceHeadEntryId, Long targetHeadEntryId, String instructions) {}
