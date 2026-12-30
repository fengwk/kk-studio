package fun.fengwk.kkstudio.chatspace.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

public record ChatSpaceSessionPositionDTO(
    @JsonProperty(required = true) @Nullable Long groupId,
    @JsonProperty(required = true) @Nullable Long expectedGroupId,
    @Nullable Long beforeId,
    @Nullable Long afterId) {}
