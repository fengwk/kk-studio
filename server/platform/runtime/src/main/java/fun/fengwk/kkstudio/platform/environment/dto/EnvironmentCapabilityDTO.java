package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;

/** Capability support and negotiated enablement for the current READY environment connection. */
@Data
public class EnvironmentCapabilityDTO {
  private String name;
  private boolean enabled;
}
