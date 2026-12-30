package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import lombok.ToString;

/** Successful CLI redemption response; EnvironmentService populates all four fields. */
@Data
public class EnvironmentBindResponseDTO {
  private String environmentId;
  private String environmentName;
  @ToString.Exclude private String daemonToken;
  private String studioPublicKey;
  private String deploymentId;
}
