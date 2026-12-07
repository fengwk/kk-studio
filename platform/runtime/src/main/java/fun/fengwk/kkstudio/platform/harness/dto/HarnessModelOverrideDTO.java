package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import org.jspecify.annotations.Nullable;

/** Driver-specific, request-only model override. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
  @JsonSubTypes.Type(value = HarnessModelOverrideDTO.BuiltinDTO.class, name = "BUILTIN"),
  @JsonSubTypes.Type(value = HarnessModelOverrideDTO.LocalDTO.class, name = "LOCAL")
})
public sealed interface HarnessModelOverrideDTO {

  /** A Builtin Agent selects one of its owner's Models or ModelGroups. */
  @JsonTypeName("BUILTIN")
  record BuiltinDTO(String modelName, @Nullable String variant)
      implements HarnessModelOverrideDTO {}

  /** A Local Agent can override either native model setting independently. */
  @JsonTypeName("LOCAL")
  record LocalDTO(@Nullable String model, @Nullable String effort)
      implements HarnessModelOverrideDTO {}
}
