package fun.fengwk.kkstudio.studio.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ChatSpaceArchiveDTO(
    @JsonProperty(required = true) boolean archived, String expectedVersion) {}
