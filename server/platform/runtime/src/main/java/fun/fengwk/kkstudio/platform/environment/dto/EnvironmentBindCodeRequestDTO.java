package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;

/** Version precondition for issuing a bind code. */
@Data
public class EnvironmentBindCodeRequestDTO {
  private Long expectedVersion;
}
