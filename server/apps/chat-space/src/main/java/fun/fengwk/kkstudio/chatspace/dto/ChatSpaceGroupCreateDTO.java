package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceGroupCreateDTO(
    @Nullable UUID parentId, String name, String expectedTreeVersion) {}
