package fun.fengwk.kkstudio.chatspace.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceSessionPositionDTO(
    @JsonProperty(required = true) @Nullable UUID groupId,
    @JsonProperty(required = true) @Nullable UUID expectedGroupId,
    @Nullable UUID beforeId,
    @Nullable UUID afterId) {}
