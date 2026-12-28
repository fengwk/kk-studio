package fun.fengwk.kkstudio.chatspace.dto;

import java.util.UUID;

public record ChatSpaceMergeCreateDTO(
    UUID sourceThreadId, UUID sourceHeadEntryId, UUID targetHeadEntryId, String instructions) {}
