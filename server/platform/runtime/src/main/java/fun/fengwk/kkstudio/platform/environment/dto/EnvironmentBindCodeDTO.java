package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import lombok.ToString;

import java.time.Instant;

/** One-time binding code returned only to the signed-in Environment owner. */
@Data
public class EnvironmentBindCodeDTO {
  @ToString.Exclude private String code;
  private Instant expiresAt;
}
