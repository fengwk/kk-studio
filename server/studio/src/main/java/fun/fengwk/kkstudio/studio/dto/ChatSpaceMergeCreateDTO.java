package fun.fengwk.kkstudio.studio.dto;

public record ChatSpaceMergeCreateDTO(
    Long sourceThreadId, Long sourceHeadEntryId, Long targetHeadEntryId, String instructions) {}
