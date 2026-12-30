package fun.fengwk.kkstudio.studio.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

public record SpaceSessionPositionDTO(
    @JsonProperty(required = true) @Nullable Long folderId,
    @JsonProperty(required = true) @Nullable Long expectedFolderId,
    @Nullable Long beforeId,
    @Nullable Long afterId) {}
