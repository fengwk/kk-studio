package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.util.List;

public record HarnessLocalModelsDTO(
    Kind kind,
    List<HarnessLocalModelDTO> models,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String detail) {
  public enum Kind {
    OK,
    UNAUTHENTICATED,
    UNSUPPORTED
  }
}
