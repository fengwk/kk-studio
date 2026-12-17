package fun.fengwk.kkstudio.chatspace.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ChatSpaceArchiveDTO(
    @JsonProperty(required = true) boolean archived, String expectedVersion) {}
