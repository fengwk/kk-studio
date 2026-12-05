package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceCanvasCreateDTO(
    @Nullable UUID groupId, String title, String expectedTreeVersion) {}
