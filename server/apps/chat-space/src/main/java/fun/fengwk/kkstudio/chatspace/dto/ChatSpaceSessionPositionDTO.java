package fun.fengwk.kkstudio.chatspace.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceSessionPositionDTO(
    @Nullable UUID groupId,
    @JsonProperty(required = true) int position,
    String expectedTreeVersion) {}
