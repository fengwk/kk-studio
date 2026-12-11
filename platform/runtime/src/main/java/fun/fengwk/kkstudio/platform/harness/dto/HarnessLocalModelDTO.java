package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.util.List;

public record HarnessLocalModelDTO(
    String id,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String displayName,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String providerId,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String providerName,
    List<String> effortLevels,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String defaultEffort,
    boolean isDefault,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String disabledReason) {}
