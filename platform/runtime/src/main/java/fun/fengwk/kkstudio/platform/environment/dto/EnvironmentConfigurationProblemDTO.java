package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

/**
 * De-identified failure applying one capability configuration, visible on the owner's environment
 * card.
 */
@Data
public class EnvironmentConfigurationProblemDTO {
  private String capability;
  private Long version;
  private String code;
  private @Nullable String field;
}
