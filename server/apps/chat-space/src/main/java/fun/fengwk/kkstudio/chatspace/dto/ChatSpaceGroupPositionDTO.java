package fun.fengwk.kkstudio.chatspace.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceGroupPositionDTO(
    @JsonProperty(required = true) @Nullable UUID parentId,
    @JsonProperty(required = true) @Nullable UUID expectedParentId,
    @Nullable UUID beforeId,
    @Nullable UUID afterId) {}
