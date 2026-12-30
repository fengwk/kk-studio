package fun.fengwk.kkstudio.chatspace.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

public record ChatSpaceGroupPositionDTO(
    @JsonProperty(required = true) @Nullable Long parentId,
    @JsonProperty(required = true) @Nullable Long expectedParentId,
    @Nullable Long beforeId,
    @Nullable Long afterId) {}
